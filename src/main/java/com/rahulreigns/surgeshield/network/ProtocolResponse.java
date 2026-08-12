package com.rahulreigns.surgeshield.network;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Wire response frame payload paired with its {@link ResponseStatus}.
 */
public record ProtocolResponse(ResponseStatus status, byte[] payload) {
    private static final byte[] EMPTY = new byte[0];

    public ProtocolResponse {
        Objects.requireNonNull(status, "status can't be null");
        payload = payload == null ? EMPTY : payload;
    }

    public static ProtocolResponse ok(byte[] payload) {
        return new ProtocolResponse(ResponseStatus.OK, payload);
    }

    public static ProtocolResponse ok(String text) {
        return ok(utf8(text));
    }

    public static ProtocolResponse notFound(String message) {
        return new ProtocolResponse(ResponseStatus.NOT_FOUND, utf8(message));
    }

    public static ProtocolResponse invalidCommand(String message) {
        return new ProtocolResponse(ResponseStatus.INVALID_COMMAND, utf8(message));
    }

    public static ProtocolResponse unknownTenant(String message) {
        return new ProtocolResponse(ResponseStatus.UNKNOWN_TENANT, utf8(message));
    }

    public static ProtocolResponse upstreamError(String message) {
        return new ProtocolResponse(ResponseStatus.UPSTREAM_ERROR, utf8(message));
    }

    public static ProtocolResponse internalError(String message) {
        return new ProtocolResponse(ResponseStatus.INTERNAL_ERROR, utf8(message));
    }

    public static ProtocolResponse overloaded(String message) {
        return new ProtocolResponse(ResponseStatus.OVERLOADED, utf8(message));
    }

    public static ProtocolResponse staleOk(byte[] payload) {
        return new ProtocolResponse(ResponseStatus.STALE_OK, payload);
    }

    public static ProtocolResponse staleOk(String text) {
        return staleOk(utf8(text));
    }

    public static ProtocolResponse rateLimited(String message) {
        return new ProtocolResponse(ResponseStatus.RATE_LIMITED, utf8(message));
    }

    public String payloadAsUtf8() {
        return new String(payload, StandardCharsets.UTF_8);
    }

    private static byte[] utf8(String text) {
        return text == null ? EMPTY : text.getBytes(StandardCharsets.UTF_8);
    }
}
