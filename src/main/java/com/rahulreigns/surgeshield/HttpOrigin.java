package com.rahulreigns.surgeshield;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.nio.charset.StandardCharsets;

/** Trusted, fixed-size HTTP origin used by the controlled demo; never takes a client URL. */
final class HttpOrigin implements Origin, AutoCloseable {
    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(1)).build();
    private final URI base;
    HttpOrigin(int port) { base = URI.create("http://127.0.0.1:" + port + "/data/"); }

    @Override public Result load(String tenant, String key) throws Exception {
        var request = HttpRequest.newBuilder(base.resolve(tenant + "/" + key))
                .timeout(Duration.ofMillis(1500)).GET().build();
        // The only origin is our loopback simulator, which emits a small fixed payload.
        var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        int status = response.statusCode();
        if (status == 200 && response.body().length <= TenantCache.MAX_VALUE_BYTES)
            return Result.ok(new String(response.body(), StandardCharsets.UTF_8));
        if (status == 404) return Result.error(Status.MISSING);
        if (status == 429 || status >= 500) return Result.error(Status.TRANSIENT_ERROR);
        return Result.error(Status.PERMANENT_ERROR);
    }
    @Override public void close() { client.close(); }
}
