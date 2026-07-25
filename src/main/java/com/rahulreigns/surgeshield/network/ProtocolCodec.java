package com.rahulreigns.surgeshield.network;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * Length-prefixed binary protocol codec for SurgeShield TCP streams.
 *
 * <p>Frame layout:
 * <pre>
 *   Request:  [frameLength:4B][opCode:1B][op-specific payload]
 *     PING:   [opCode=0x01]
 *     GET:    [opCode=0x02][tenantLen:2B][tenantUtf8][keyLen:4B][keyUtf8]
 *     STATUS: [opCode=0x03]
 *   Response: [frameLength:4B][statusCode:1B][payloadLen:4B][payloadBytes]
 * </pre>
 *
 * <p>Frame lengths are validated against configured limits before allocating payload buffers.
 */
public final class ProtocolCodec {
    private static final int HEADER_BYTES = Integer.BYTES;
    private static final int RESPONSE_HEADER_BYTES = 1 + Integer.BYTES;

    private ProtocolCodec() {
    }

    public static Optional<ProtocolRequest> readRequest(InputStream in, int maxRequestBytes) throws IOException {
        if (maxRequestBytes <= 0) {
            throw new IllegalArgumentException("maxRequestBytes must be positive");
        }
        OptionalInt maybeLength = readOptionalFrameLength(in);
        if (maybeLength.isEmpty()) {
            return Optional.empty();
        }
        int frameLength = maybeLength.getAsInt();
        if (frameLength <= 0 || frameLength > maxRequestBytes) {
            throw new ProtocolException(
                    "Request frame length " + frameLength + " outside allowed range [1, " + maxRequestBytes + "]");
        }

        byte[] body = new byte[frameLength];
        readFully(in, body);
        return Optional.of(decodeRequestBody(body));
    }

    public static ProtocolRequest decodeRequestBody(byte[] body) throws ProtocolException {
        if (body == null || body.length < 1) {
            throw new ProtocolException("Empty request frame");
        }
        RequestOp op = RequestOp.fromCode(body[0]);
        return switch (op) {
            case PING -> {
                if (body.length != 1) {
                    throw new ProtocolException("PING request must not contain payload");
                }
                yield new ProtocolRequest.Ping();
            }
            case STATUS -> {
                if (body.length != 1) {
                    throw new ProtocolException("STATUS request must not contain payload");
                }
                yield new ProtocolRequest.Status();
            }
            case GET -> decodeGetRequest(body);
        };
    }

    private static ProtocolRequest.Get decodeGetRequest(byte[] body) throws ProtocolException {
        ByteBuffer buf = ByteBuffer.wrap(body, 1, body.length - 1);
        if (buf.remaining() < Short.BYTES) {
            throw new ProtocolException("GET frame missing tenantId length");
        }
        int tenantLen = Short.toUnsignedInt(buf.getShort());
        if (tenantLen == 0 || buf.remaining() < tenantLen + Integer.BYTES) {
            throw new ProtocolException("Invalid tenantId length in GET frame: " + tenantLen);
        }
        byte[] tenantBytes = new byte[tenantLen];
        buf.get(tenantBytes);
        String tenantId = decodeUtf8Strict(tenantBytes, "tenantId");
        if (tenantId.isBlank()) {
            throw new ProtocolException("tenantId can't be blank");
        }

        int keyLen = buf.getInt();
        if (keyLen <= 0 || buf.remaining() != keyLen) {
            throw new ProtocolException("Invalid key length in GET frame: " + keyLen);
        }
        byte[] keyBytes = new byte[keyLen];
        buf.get(keyBytes);
        String key = decodeUtf8Strict(keyBytes, "key");
        if (key.isBlank()) {
            throw new ProtocolException("key can't be blank");
        }
        return new ProtocolRequest.Get(tenantId, key);
    }

    public static void writeRequest(OutputStream out, ProtocolRequest request, int maxRequestBytes)
            throws IOException {
        byte[] body = encodeRequestBody(request);
        if (body.length > maxRequestBytes) {
            throw new ProtocolException(
                    "Encoded request size " + body.length + " exceeds maxRequestBytes " + maxRequestBytes);
        }
        ByteBuffer frame = ByteBuffer.allocate(HEADER_BYTES + body.length);
        frame.putInt(body.length);
        frame.put(body);
        out.write(frame.array());
        out.flush();
    }

    public static byte[] encodeRequestBody(ProtocolRequest request) throws ProtocolException {
        return switch (request) {
            case ProtocolRequest.Ping() -> new byte[]{RequestOp.PING.code()};
            case ProtocolRequest.Status() -> new byte[]{RequestOp.STATUS.code()};
            case ProtocolRequest.Get(String tenantId, String key) -> {
                if (tenantId == null || tenantId.isBlank()) {
                    throw new ProtocolException("tenantId can't be blank");
                }
                if (key == null || key.isBlank()) {
                    throw new ProtocolException("key can't be blank");
                }
                byte[] tenantBytes = tenantId.getBytes(StandardCharsets.UTF_8);
                if (tenantBytes.length > 65_535) {
                    throw new ProtocolException("tenantId exceeds 65535 UTF-8 bytes");
                }
                byte[] keyBytes = key.getBytes(StandardCharsets.UTF_8);
                ByteBuffer buf = ByteBuffer.allocate(
                        1 + Short.BYTES + tenantBytes.length + Integer.BYTES + keyBytes.length);
                buf.put(RequestOp.GET.code());
                buf.putShort((short) tenantBytes.length);
                buf.put(tenantBytes);
                buf.putInt(keyBytes.length);
                buf.put(keyBytes);
                yield buf.array();
            }
        };
    }

    public static void writeResponse(OutputStream out, ProtocolResponse response, int maxResponseBytes)
            throws IOException {
        ProtocolResponse effective = response;
        long frameLengthLong = (long) RESPONSE_HEADER_BYTES + effective.payload().length;
        if (frameLengthLong > maxResponseBytes) {
            String msg = "Response size " + frameLengthLong + " exceeds maxResponseBytes " + maxResponseBytes;
            byte[] msgBytes = msg.getBytes(StandardCharsets.UTF_8);
            int maxMsgPayload = Math.max(0, maxResponseBytes - RESPONSE_HEADER_BYTES);
            if (msgBytes.length > maxMsgPayload) {
                byte[] truncated = new byte[maxMsgPayload];
                System.arraycopy(msgBytes, 0, truncated, 0, maxMsgPayload);
                effective = new ProtocolResponse(ResponseStatus.INTERNAL_ERROR, truncated);
            } else {
                effective = ProtocolResponse.internalError(msg);
            }
        }

        byte[] payload = effective.payload();
        int frameLength = RESPONSE_HEADER_BYTES + payload.length;
        ByteBuffer frame = ByteBuffer.allocate(HEADER_BYTES + frameLength);
        frame.putInt(frameLength);
        frame.put(effective.status().code());
        frame.putInt(payload.length);
        frame.put(payload);
        out.write(frame.array());
        out.flush();
    }

    public static ProtocolResponse readResponse(InputStream in, int maxResponseBytes) throws IOException {
        if (maxResponseBytes < RESPONSE_HEADER_BYTES) {
            throw new IllegalArgumentException("maxResponseBytes too small");
        }
        OptionalInt maybeLength = readOptionalFrameLength(in);
        if (maybeLength.isEmpty()) {
            throw new EOFException("Connection closed before response arrived");
        }
        int frameLength = maybeLength.getAsInt();
        if (frameLength < RESPONSE_HEADER_BYTES || frameLength > maxResponseBytes) {
            throw new ProtocolException(
                    "Response frame length " + frameLength + " outside allowed range ["
                            + RESPONSE_HEADER_BYTES + ", " + maxResponseBytes + "]");
        }

        byte[] body = new byte[frameLength];
        readFully(in, body);
        ByteBuffer buf = ByteBuffer.wrap(body);
        ResponseStatus status = ResponseStatus.fromCode(buf.get());
        int payloadLen = buf.getInt();
        if (payloadLen < 0 || buf.remaining() != payloadLen) {
            throw new ProtocolException("Invalid payload length in response frame: " + payloadLen);
        }
        byte[] payload = new byte[payloadLen];
        buf.get(payload);
        return new ProtocolResponse(status, payload);
    }

    private static OptionalInt readOptionalFrameLength(InputStream in) throws IOException {
        byte[] header = new byte[HEADER_BYTES];
        int offset = 0;
        while (offset < HEADER_BYTES) {
            int read = in.read(header, offset, HEADER_BYTES - offset);
            if (read == -1) {
                if (offset == 0) {
                    return OptionalInt.empty();
                }
                throw new ProtocolException("Truncated frame length header (" + offset + " of 4 bytes)");
            }
            offset += read;
        }
        return OptionalInt.of(ByteBuffer.wrap(header).getInt());
    }

    private static void readFully(InputStream in, byte[] target) throws IOException {
        int offset = 0;
        while (offset < target.length) {
            int read = in.read(target, offset, target.length - offset);
            if (read == -1) {
                throw new ProtocolException(
                        "Truncated frame body (" + offset + " of " + target.length + " bytes)");
            }
            offset += read;
        }
    }

    private static String decodeUtf8Strict(byte[] bytes, String fieldName) throws ProtocolException {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            CharBuffer decoded = decoder.decode(ByteBuffer.wrap(bytes));
            return decoded.toString();
        } catch (CharacterCodingException e) {
            throw new ProtocolException("Invalid UTF-8 encoding in " + fieldName, e);
        }
    }
}
