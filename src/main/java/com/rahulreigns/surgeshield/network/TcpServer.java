package com.rahulreigns.surgeshield.network;

import com.rahulreigns.surgeshield.config.ServerConfig;
import com.rahulreigns.surgeshield.coordination.CacheCoordinator;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Virtual-thread-per-connection TCP server supporting persistent connections, sequential
 * request handling, bounded active connections, and graceful shutdown.
 */
public final class TcpServer implements AutoCloseable {
    private static final int REJECTION_WRITE_TIMEOUT_MILLIS = 500;

    private final ServerConfig config;
    private final CommandDispatcher dispatcher;
    private final Semaphore connectionPermits;
    private final ExecutorService connectionExecutor;
    private final Set<Socket> openSockets = ConcurrentHashMap.newKeySet();
    private final AtomicInteger activeConnections = new AtomicInteger();
    private final AtomicInteger inFlightRequests = new AtomicInteger();
    private final Object inFlightLock = new Object();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile ServerSocket serverSocket;
    private volatile Thread acceptorThread;

    public TcpServer(ServerConfig config, CacheCoordinator coordinator) {
        this.config = Objects.requireNonNull(config, "config can't be null");
        Objects.requireNonNull(coordinator, "coordinator can't be null");
        this.dispatcher = new CommandDispatcher(coordinator, activeConnections::get);
        this.connectionPermits = new Semaphore(config.maxActiveConnections());
        this.connectionExecutor = Executors.newVirtualThreadPerTaskExecutor();
    }

    public TcpServer(ServerConfig config, CommandDispatcher dispatcher) {
        this.config = Objects.requireNonNull(config, "config can't be null");
        this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher can't be null");
        this.connectionPermits = new Semaphore(config.maxActiveConnections());
        this.connectionExecutor = Executors.newVirtualThreadPerTaskExecutor();
    }

    public synchronized void start() throws IOException {
        if (closed.get()) {
            throw new IllegalStateException("TcpServer has already been closed");
        }
        if (running.get()) {
            throw new IllegalStateException("TcpServer is already running");
        }
        ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(config.host(), config.port()), config.backlog());
        this.serverSocket = socket;
        this.running.set(true);

        Thread acceptor = Thread.ofPlatform()
                .name("surgeshield-tcp-acceptor")
                .start(this::acceptLoop);
        this.acceptorThread = acceptor;
    }

    public int port() {
        ServerSocket socket = serverSocket;
        if (socket == null) {
            throw new IllegalStateException("TcpServer has not been started");
        }
        return socket.getLocalPort();
    }

    public boolean isRunning() {
        return running.get();
    }

    public int activeConnections() {
        return activeConnections.get();
    }

    private void acceptLoop() {
        ServerSocket socket = serverSocket;
        while (running.get() && socket != null && !socket.isClosed()) {
            Socket clientSocket;
            try {
                clientSocket = socket.accept();
            } catch (SocketException e) {
                if (!running.get() || socket.isClosed()) {
                    break;
                }
                continue;
            } catch (IOException e) {
                if (!running.get()) {
                    break;
                }
                continue;
            }

            if (!running.get()) {
                closeQuietly(clientSocket);
                break;
            }
            if (!connectionPermits.tryAcquire()) {
                rejectOverloadedConnection(clientSocket);
                continue;
            }

            boolean handedOff = false;
            try {
                openSockets.add(clientSocket);
                activeConnections.incrementAndGet();
                connectionExecutor.execute(() -> handleConnection(clientSocket));
                handedOff = true;
            } catch (RuntimeException ignored) {
                // Reject cleanly if executor shut down concurrently.
            } finally {
                if (!handedOff) {
                    openSockets.remove(clientSocket);
                    activeConnections.decrementAndGet();
                    connectionPermits.release();
                    closeQuietly(clientSocket);
                }
            }
        }
    }

    private void handleConnection(Socket socket) {
        try {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout((int) Math.min(Integer.MAX_VALUE, config.readTimeout().toMillis()));
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = new BufferedOutputStream(socket.getOutputStream());

            while (running.get()) {
                Optional<ProtocolRequest> maybeRequest =
                        ProtocolCodec.readRequest(in, config.maxRequestBytes());
                if (maybeRequest.isEmpty()) {
                    break;
                }

                inFlightRequests.incrementAndGet();
                try {
                    ProtocolResponse response;
                    try {
                        response = dispatcher.dispatch(maybeRequest.get());
                    } catch (RuntimeException e) {
                        response = ProtocolResponse.internalError("Internal server error");
                    }
                    ProtocolCodec.writeResponse(out, response, config.maxResponseBytes());
                } finally {
                    if (inFlightRequests.decrementAndGet() == 0) {
                        synchronized (inFlightLock) {
                            inFlightLock.notifyAll();
                        }
                    }
                }
            }
        } catch (ProtocolException e) {
            sendErrorQuietly(socket, ProtocolResponse.invalidCommand(e.getMessage()));
        } catch (SocketTimeoutException | EOFException ignored) {
            // Idle read timeout or client disconnect mid-stream.
        } catch (IOException ignored) {
            // Connection reset or closed during server shutdown.
        } finally {
            openSockets.remove(socket);
            activeConnections.decrementAndGet();
            connectionPermits.release();
            closeQuietly(socket);
        }
    }

    private void rejectOverloadedConnection(Socket clientSocket) {
        sendErrorQuietly(clientSocket, ProtocolResponse.internalError("Server connection capacity reached"));
        closeQuietly(clientSocket);
    }

    private void sendErrorQuietly(Socket socket, ProtocolResponse errorResponse) {
        try {
            if (!socket.isClosed()) {
                socket.setSoTimeout(REJECTION_WRITE_TIMEOUT_MILLIS);
                OutputStream out = socket.getOutputStream();
                ProtocolCodec.writeResponse(out, errorResponse, config.maxResponseBytes());
            }
        } catch (IOException ignored) {
            // Best-effort diagnostic response before closing socket.
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        running.set(false);
        closeQuietly(serverSocket);

        Thread acceptor = acceptorThread;
        if (acceptor != null) {
            try {
                acceptor.join(1_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        awaitInFlightRequests();

        for (Socket socket : openSockets) {
            closeQuietly(socket);
        }

        connectionExecutor.shutdown();
        try {
            if (!connectionExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                connectionExecutor.shutdownNow();
                connectionExecutor.awaitTermination(1, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            connectionExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private void awaitInFlightRequests() {
        long graceNanos = config.shutdownGracePeriod().toNanos();
        if (graceNanos <= 0 || inFlightRequests.get() == 0) {
            return;
        }
        long deadline = System.nanoTime() + graceNanos;
        synchronized (inFlightLock) {
            while (inFlightRequests.get() > 0) {
                long remainingNanos = deadline - System.nanoTime();
                if (remainingNanos <= 0) {
                    break;
                }
                long waitMillis = remainingNanos / 1_000_000L;
                int extraNanos = (int) (remainingNanos % 1_000_000L);
                try {
                    inFlightLock.wait(waitMillis, extraNanos);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
                // Cleanup helper.
            }
        }
    }
}
