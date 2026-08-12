package com.rahulreigns.surgeshield.network;

import com.rahulreigns.surgeshield.coordination.CacheCoordinator;
import com.rahulreigns.surgeshield.coordination.GetOutcome;

import java.util.Objects;
import java.util.function.IntSupplier;

/**
 * Dispatches decoded {@link ProtocolRequest} commands to {@link CacheCoordinator} and
 * maps domain outcomes into {@link ProtocolResponse} frames.
 */
public final class CommandDispatcher {
    private final CacheCoordinator coordinator;
    private final IntSupplier activeConnectionsSupplier;

    public CommandDispatcher(CacheCoordinator coordinator, IntSupplier activeConnectionsSupplier) {
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator can't be null");
        this.activeConnectionsSupplier = Objects.requireNonNull(
                activeConnectionsSupplier, "activeConnectionsSupplier can't be null");
    }

    public ProtocolResponse dispatch(ProtocolRequest request) {
        Objects.requireNonNull(request, "request can't be null");
        return switch (request) {
            case ProtocolRequest.Ping() -> ProtocolResponse.ok("PONG");
            case ProtocolRequest.Status() -> ProtocolResponse.ok(formatStatus());
            case ProtocolRequest.Get(String tenantId, String key) -> mapGetOutcome(coordinator.get(tenantId, key));
        };
    }

    private String formatStatus() {
        return "STATUS=UP activeConnections=" + activeConnectionsSupplier.getAsInt()
                + " registeredTenants=" + coordinator.registeredTenantCount();
    }

    private static ProtocolResponse mapGetOutcome(GetOutcome outcome) {
        return switch (outcome.status()) {
            case HIT, MISS_LOADED -> ProtocolResponse.ok(outcome.value());
            case STALE_HIT -> ProtocolResponse.staleOk(outcome.value());
            case NOT_FOUND -> ProtocolResponse.notFound(outcome.errorMessage());
            case UNKNOWN_TENANT -> ProtocolResponse.unknownTenant(outcome.errorMessage());
            case INVALID_REQUEST -> ProtocolResponse.invalidCommand(outcome.errorMessage());
            case UPSTREAM_FAILURE -> ProtocolResponse.upstreamError(outcome.errorMessage());
            case OVERLOADED -> ProtocolResponse.overloaded(outcome.errorMessage());
            case RATE_LIMITED -> ProtocolResponse.rateLimited(outcome.errorMessage());
            case INTERNAL_ERROR -> ProtocolResponse.internalError(outcome.errorMessage());
        };
    }
}
