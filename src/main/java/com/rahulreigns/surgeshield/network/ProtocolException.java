package com.rahulreigns.surgeshield.network;

import java.io.IOException;

/**
 * Thrown when an incoming or outgoing frame violates protocol framing or bounds rules.
 */
public class ProtocolException extends IOException {

    public ProtocolException(String message) {
        super(message);
    }

    public ProtocolException(String message, Throwable cause) {
        super(message, cause);
    }
}
