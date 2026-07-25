package com.rahulreigns.surgeshield.network;

/**
 * Decoded TCP protocol request.
 */
public sealed interface ProtocolRequest permits ProtocolRequest.Ping, ProtocolRequest.Get, ProtocolRequest.Status {

    record Ping() implements ProtocolRequest {
    }

    record Get(String tenantId, String key) implements ProtocolRequest {
    }

    record Status() implements ProtocolRequest {
    }
}
