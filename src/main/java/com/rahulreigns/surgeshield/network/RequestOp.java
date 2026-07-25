package com.rahulreigns.surgeshield.network;

/**
 * Supported wire opcodes for SurgeShield's TCP protocol.
 */
public enum RequestOp {
    PING((byte) 0x01),
    GET((byte) 0x02),
    STATUS((byte) 0x03);

    private final byte code;

    RequestOp(byte code) {
        this.code = code;
    }

    public byte code() {
        return code;
    }

    public static RequestOp fromCode(byte code) throws ProtocolException {
        return switch (code) {
            case 0x01 -> PING;
            case 0x02 -> GET;
            case 0x03 -> STATUS;
            default -> throw new ProtocolException("Unknown opcode: 0x" + Integer.toHexString(Byte.toUnsignedInt(code)));
        };
    }
}
