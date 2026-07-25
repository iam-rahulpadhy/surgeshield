package com.rahulreigns.surgeshield.network;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProtocolCodecTest {

    @Test
    void roundTripPingStatusGetAndResponsesWithSpecialCharacters() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ProtocolCodec.writeRequest(out, new ProtocolRequest.Ping(), 4096);
        ProtocolCodec.writeRequest(out, new ProtocolRequest.Status(), 4096);
        ProtocolCodec.writeRequest(out, new ProtocolRequest.Get("tenant-1", "key with spaces\nand\ttabs"), 4096);

        // Feed stream 1 byte at a time to verify fragmented/partial-read handling
        InputStream fragmented = oneByteAtATime(out.toByteArray());
        assertEquals(Optional.of(new ProtocolRequest.Ping()), ProtocolCodec.readRequest(fragmented, 4096));
        assertEquals(Optional.of(new ProtocolRequest.Status()), ProtocolCodec.readRequest(fragmented, 4096));
        assertEquals(
                Optional.of(new ProtocolRequest.Get("tenant-1", "key with spaces\nand\ttabs")),
                ProtocolCodec.readRequest(fragmented, 4096));
        assertEquals(Optional.empty(), ProtocolCodec.readRequest(fragmented, 4096));

        byte[] binaryPayload = new byte[]{0, 1, 2, '\r', '\n', -1, -128, 42};
        ByteArrayOutputStream respOut = new ByteArrayOutputStream();
        ProtocolCodec.writeResponse(respOut, ProtocolResponse.ok(binaryPayload), 4096);
        ProtocolCodec.writeResponse(respOut, ProtocolResponse.unknownTenant("missing"), 4096);

        InputStream respStream = oneByteAtATime(respOut.toByteArray());
        ProtocolResponse first = ProtocolCodec.readResponse(respStream, 4096);
        assertEquals(ResponseStatus.OK, first.status());
        assertArrayEquals(binaryPayload, first.payload());

        ProtocolResponse second = ProtocolCodec.readResponse(respStream, 4096);
        assertEquals(ResponseStatus.UNKNOWN_TENANT, second.status());
        assertEquals("missing", second.payloadAsUtf8());
    }

    @Test
    void rejectsOversizedOrMalformedFramesBeforeBufferAllocation() {
        // Length = Integer.MAX_VALUE must be rejected before attempting a 2GB allocation
        byte[] hugeHeader = ByteBuffer.allocate(4).putInt(Integer.MAX_VALUE).array();
        assertThrows(ProtocolException.class,
                () -> ProtocolCodec.readRequest(new ByteArrayInputStream(hugeHeader), 1024));

        // Length = -1 must NOT be treated as EOF
        byte[] minusOneHeader = ByteBuffer.allocate(4).putInt(-1).array();
        assertThrows(ProtocolException.class,
                () -> ProtocolCodec.readRequest(new ByteArrayInputStream(minusOneHeader), 1024));

        // Length = 0 invalid
        byte[] zeroHeader = ByteBuffer.allocate(4).putInt(0).array();
        assertThrows(ProtocolException.class,
                () -> ProtocolCodec.readRequest(new ByteArrayInputStream(zeroHeader), 1024));

        // Truncated header (2 bytes)
        assertThrows(ProtocolException.class,
                () -> ProtocolCodec.readRequest(new ByteArrayInputStream(new byte[]{0, 0}), 1024));

        // Truncated body (declared 5 bytes, only 2 present)
        byte[] truncatedBody = ByteBuffer.allocate(6).putInt(5).put((byte) 0x01).put((byte) 0x00).array();
        assertThrows(ProtocolException.class,
                () -> ProtocolCodec.readRequest(new ByteArrayInputStream(truncatedBody), 1024));

        // Unknown opcode 0x7F
        byte[] badOpcode = ByteBuffer.allocate(5).putInt(1).put((byte) 0x7F).array();
        assertThrows(ProtocolException.class,
                () -> ProtocolCodec.readRequest(new ByteArrayInputStream(badOpcode), 1024));

        // PING with trailing byte
        byte[] badPing = ByteBuffer.allocate(6).putInt(2).put(RequestOp.PING.code()).put((byte) 9).array();
        assertThrows(ProtocolException.class,
                () -> ProtocolCodec.readRequest(new ByteArrayInputStream(badPing), 1024));

        // GET with invalid UTF-8 bytes in key
        byte[] badUtf8Get = ByteBuffer.allocate(16)
                .putInt(12)
                .put(RequestOp.GET.code())
                .putShort((short) 1).put((byte) 't')
                .putInt(4).put(new byte[]{(byte) 0xFF, (byte) 0xFE, (byte) 0xFD, (byte) 0xFC})
                .array();
        assertThrows(ProtocolException.class,
                () -> ProtocolCodec.readRequest(new ByteArrayInputStream(badUtf8Get), 1024));

        // Response EOF
        assertThrows(EOFException.class,
                () -> ProtocolCodec.readResponse(new ByteArrayInputStream(new byte[0]), 1024));
    }

    @Test
    void responseExceedingMaxResponseBytesDegradesToBoundedInternalError() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] largePayload = "x".repeat(500).getBytes(StandardCharsets.UTF_8);
        ProtocolCodec.writeResponse(out, ProtocolResponse.ok(largePayload), 128);

        ProtocolResponse decoded = ProtocolCodec.readResponse(new ByteArrayInputStream(out.toByteArray()), 128);
        assertEquals(ResponseStatus.INTERNAL_ERROR, decoded.status());
        assertTrue(decoded.payloadAsUtf8().contains("exceeds maxResponseBytes"));
    }

    private static InputStream oneByteAtATime(byte[] data) {
        return new FilterInputStream(new ByteArrayInputStream(data)) {
            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                return super.read(b, off, Math.min(1, len));
            }
        };
    }
}
