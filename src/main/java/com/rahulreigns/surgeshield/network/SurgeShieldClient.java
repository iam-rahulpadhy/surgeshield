package com.rahulreigns.surgeshield.network;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;

/**
 * Synchronous persistent TCP client speaking SurgeShield's length-prefixed binary protocol.
 */
public final class SurgeShieldClient implements AutoCloseable {
    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final int maxRequestBytes;
    private final int maxResponseBytes;

    public SurgeShieldClient(
            String host,
            int port,
            Duration connectTimeout,
            Duration readTimeout,
            int maxRequestBytes,
            int maxResponseBytes) throws IOException {
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("host can't be blank");
        }
        if (connectTimeout == null || !connectTimeout.isPositive()) {
            throw new IllegalArgumentException("connectTimeout must be positive");
        }
        if (readTimeout == null || !readTimeout.isPositive()) {
            throw new IllegalArgumentException("readTimeout must be positive");
        }
        this.maxRequestBytes = maxRequestBytes;
        this.maxResponseBytes = maxResponseBytes;
        this.socket = new Socket();
        this.socket.connect(
                new InetSocketAddress(host, port),
                (int) Math.min(Integer.MAX_VALUE, connectTimeout.toMillis()));
        this.socket.setSoTimeout((int) Math.min(Integer.MAX_VALUE, readTimeout.toMillis()));
        this.socket.setTcpNoDelay(true);
        this.in = new BufferedInputStream(socket.getInputStream());
        this.out = new BufferedOutputStream(socket.getOutputStream());
    }

    public SurgeShieldClient(String host, int port) throws IOException {
        this(host, port, Duration.ofSeconds(2), Duration.ofSeconds(5), 64 * 1024, 2 * 1024 * 1024);
    }

    public ProtocolResponse ping() throws IOException {
        return send(new ProtocolRequest.Ping());
    }

    public ProtocolResponse status() throws IOException {
        return send(new ProtocolRequest.Status());
    }

    public ProtocolResponse get(String tenantId, String key) throws IOException {
        return send(new ProtocolRequest.Get(tenantId, key));
    }

    public ProtocolResponse send(ProtocolRequest request) throws IOException {
        ProtocolCodec.writeRequest(out, request, maxRequestBytes);
        return ProtocolCodec.readResponse(in, maxResponseBytes);
    }

    public InputStream rawInputStream() {
        return in;
    }

    public OutputStream rawOutputStream() {
        return out;
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
