package com.rahulreigns.surgeshield.network;

/**
 * Wire response status codes returned by the SurgeShield TCP server.
 */
public enum ResponseStatus {
    OK((byte) 0x00),
    NOT_FOUND((byte) 0x01),
    INVALID_COMMAND((byte) 0x02),
    UNKNOWN_TENANT((byte) 0x03),
    UPSTREAM_ERROR((byte) 0x04),
    INTERNAL_ERROR((byte) 0x05),
    OVERLOADED((byte) 0x06);

    private final byte code;

    ResponseStatus(byte code) {
        this.code = code;
    }

    public byte code() {
        return code;
    }

    public static ResponseStatus fromCode(byte code) throws ProtocolException {
        return switch (code) {
            case 0x00 -> OK;
            case 0x01 -> NOT_FOUND;
            case 0x02 -> INVALID_COMMAND;
            case 0x03 -> UNKNOWN_TENANT;
            case 0x04 -> UPSTREAM_ERROR;
            case 0x05 -> INTERNAL_ERROR;
            case 0x06 -> OVERLOADED;
            default -> throw new ProtocolException(
                    "Unknown response status: 0x" + Integer.toHexString(Byte.toUnsignedInt(code)));
        };
    }
}
