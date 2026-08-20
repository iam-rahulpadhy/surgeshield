package com.rahulreigns.surgeshield;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.*;

/** Loopback-only server. Each connection runs on a virtual thread. */
final class TcpServer implements AutoCloseable {
    private static final int MAX_FRAME = 4096;
    private final ServerSocket listener;
    private final ExecutorService connections = Executors.newVirtualThreadPerTaskExecutor();
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final Semaphore slots = new Semaphore(128);
    private final CacheCoordinator cache;
    private final Thread acceptor;

    TcpServer(CacheCoordinator cache) throws IOException { this(cache, 0); }

    TcpServer(CacheCoordinator cache, int port) throws IOException {
        this.cache = cache;
        listener = new ServerSocket();
        listener.bind(new InetSocketAddress("127.0.0.1", port), 128);
        acceptor = Thread.startVirtualThread(this::acceptLoop);
    }
    int port() { return listener.getLocalPort(); }

    private void acceptLoop() {
        while (!listener.isClosed()) {
            try {
                Socket socket = listener.accept();
                if (!slots.tryAcquire()) { socket.close(); continue; }
                sockets.add(socket);
                try { connections.execute(() -> handle(socket)); }
                catch (RejectedExecutionException e) { sockets.remove(socket); slots.release(); socket.close(); }
            } catch (IOException e) {
                if (!listener.isClosed()) System.err.println("TCP accept failed: " + e.getMessage());
                break;
            }
        }
    }

    private void handle(Socket socket) {
        try (socket) {
            socket.setSoTimeout(3500); socket.setTcpNoDelay(true);
            var in = new DataInputStream(socket.getInputStream());
            var out = new DataOutputStream(socket.getOutputStream());
            while (!socket.isClosed()) {
                String request = readFrame(in);
                if (request == null) return;
                if (request.equals("PING")) { writeFrame(out, "PONG"); continue; }
                String[] parts = request.split(" ", -1);
                CacheCoordinator.Response result = parts.length == 3 && parts[0].equals("GET")
                        ? cache.get(parts[1], parts[2]) : CacheCoordinator.Response.of(CacheCoordinator.Status.INVALID);
                writeFrame(out, result.status().name() + "\t" + result.value());
            }
        } catch (IOException ignored) { /* Peer disconnected, timed out, or sent an invalid frame. */ }
        finally { sockets.remove(socket); slots.release(); }
    }

    static String readFrame(DataInputStream in) throws IOException {
        int first = in.read();
        if (first == -1) return null;
        int length = (first << 24) | (in.readUnsignedByte() << 16) | (in.readUnsignedByte() << 8) | in.readUnsignedByte();
        if (length < 1 || length > MAX_FRAME) throw new IOException("Invalid frame length");
        byte[] bytes = new byte[length]; in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }
    static void writeFrame(DataOutputStream out, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 1 || bytes.length > MAX_FRAME) throw new IOException("Invalid frame length");
        out.writeInt(bytes.length); out.write(bytes); out.flush();
    }

    static final class Client implements AutoCloseable {
        private final Socket socket = new Socket();
        private final DataInputStream in;
        private final DataOutputStream out;
        Client(int port) throws IOException {
            try {
                socket.connect(new InetSocketAddress("127.0.0.1", port), 1000);
                socket.setSoTimeout(3500); socket.setTcpNoDelay(true);
                in = new DataInputStream(socket.getInputStream()); out = new DataOutputStream(socket.getOutputStream());
            } catch (IOException e) { socket.close(); throw e; }
        }
        String send(String command) throws IOException { writeFrame(out, command); return readFrame(in); }
        CacheCoordinator.Status get(String tenant, String key) throws IOException {
            String answer = send("GET " + tenant + " " + key);
            if (answer == null) throw new EOFException("Server closed connection");
            return CacheCoordinator.Status.valueOf(answer.split("\t", 2)[0]);
        }
        @Override public void close() throws IOException { socket.close(); }
    }

    @Override public void close() {
        try { listener.close(); } catch (IOException ignored) {}
        try { acceptor.join(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        sockets.forEach(s -> { try { s.close(); } catch (IOException ignored) {} });
        connections.shutdownNow();
        try { connections.awaitTermination(2, TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
