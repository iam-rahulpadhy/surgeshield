package com.rahulreigns.surgeshield.origin;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * {@link OriginLoader} implementation backed by Java's {@link HttpClient}.
 *
 * <p>Tenants resolve exclusively against trusted base URIs configured on construction;
 * client keys are URL-encoded as query parameters and redirects are disabled.
 */
public final class HttpOriginLoader implements OriginLoader, AutoCloseable {
    private static final int READ_CHUNK_SIZE = 8192;

    private final Map<String, URI> tenantOrigins;
    private final Duration requestTimeout;
    private final int maxResponseBytes;
    private final HttpClient httpClient;

    public HttpOriginLoader(
            Map<String, URI> tenantOrigins,
            Duration connectTimeout,
            Duration requestTimeout,
            int maxResponseBytes) {
        Objects.requireNonNull(tenantOrigins, "tenantOrigins can't be null");
        if (connectTimeout == null || !connectTimeout.isPositive()) {
            throw new IllegalArgumentException("connectTimeout must be positive");
        }
        if (requestTimeout == null || !requestTimeout.isPositive()) {
            throw new IllegalArgumentException("requestTimeout must be positive");
        }
        if (maxResponseBytes <= 0) {
            throw new IllegalArgumentException("maxResponseBytes must be positive");
        }

        Map<String, URI> validated = new HashMap<>(tenantOrigins.size());
        for (Map.Entry<String, URI> entry : tenantOrigins.entrySet()) {
            String tenant = entry.getKey();
            URI baseUri = entry.getValue();
            if (tenant == null || tenant.isBlank()) {
                throw new IllegalArgumentException("Tenant ID in origin mapping can't be blank");
            }
            validated.put(tenant, validateBaseUri(baseUri));
        }
        this.tenantOrigins = Map.copyOf(validated);
        this.requestTimeout = requestTimeout;
        this.maxResponseBytes = maxResponseBytes;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    private static URI validateBaseUri(URI uri) {
        if (uri == null) {
            throw new IllegalArgumentException("Origin URI can't be null");
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("Origin URI must use http or https scheme: " + uri);
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("Origin URI must include a valid host: " + uri);
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("Origin URI must not contain userinfo: " + uri);
        }
        return uri;
    }

    @Override
    public OriginResult load(String tenantId, String key) {
        if (tenantId == null || tenantId.isBlank() || key == null || key.isBlank()) {
            return OriginResult.nonRetryableFailure(400, "Invalid tenantId or key");
        }
        URI baseUri = tenantOrigins.get(tenantId);
        if (baseUri == null) {
            return OriginResult.nonRetryableFailure(0, "No origin configured for tenant: " + tenantId);
        }

        URI targetUri = buildRequestUri(baseUri, tenantId, key);
        HttpRequest request = HttpRequest.newBuilder(targetUri)
                .timeout(requestTimeout)
                .GET()
                .build();

        try {
            HttpResponse<InputStream> response =
                    httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            int status = response.statusCode();
            try (InputStream bodyStream = response.body()) {
                if (status >= 200 && status < 300) {
                    long contentLength = response.headers().firstValueAsLong("Content-Length").orElse(-1L);
                    if (contentLength > maxResponseBytes) {
                        return OriginResult.nonRetryableFailure(
                                status,
                                "Upstream Content-Length " + contentLength
                                        + " exceeds maxResponseBytes " + maxResponseBytes);
                    }
                    byte[] payload = readBounded(bodyStream, maxResponseBytes);
                    if (payload == null) {
                        return OriginResult.nonRetryableFailure(
                                status, "Upstream response body exceeds maxResponseBytes " + maxResponseBytes);
                    }
                    return OriginResult.success(payload);
                }
                if (status == 404 || status == 410) {
                    drainQuietly(bodyStream);
                    return OriginResult.notFound();
                }
                if (isTransientStatus(status)) {
                    drainQuietly(bodyStream);
                    return OriginResult.transientFailure(status, "Upstream returned HTTP " + status);
                }
                drainQuietly(bodyStream);
                return OriginResult.nonRetryableFailure(status, "Upstream rejected request with HTTP " + status);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return OriginResult.transientFailure(0, "Origin fetch interrupted");
        } catch (IOException e) {
            return OriginResult.transientFailure(0, "Origin I/O failure: " + e.getMessage());
        }
    }

    private static boolean isTransientStatus(int status) {
        return status == 408 || status == 429 || (status >= 500 && status < 600);
    }

    private static URI buildRequestUri(URI baseUri, String tenantId, String key) {
        String sep = baseUri.getRawQuery() == null ? "?" : "&";
        String encodedTenant = encodeQueryValue(tenantId);
        String encodedKey = encodeQueryValue(key);
        return URI.create(baseUri + sep + "tenant=" + encodedTenant + "&key=" + encodedKey);
    }

    private static String encodeQueryValue(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static void drainQuietly(InputStream in) {
        if (in == null) {
            return;
        }
        try {
            byte[] buf = new byte[512];
            int remaining = 4096;
            while (remaining > 0) {
                int read = in.read(buf, 0, Math.min(buf.length, remaining));
                if (read == -1) {
                    break;
                }
                remaining -= read;
            }
        } catch (IOException ignored) {
            // Best-effort drain for HTTP keep-alive connection reuse.
        }
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        if (in == null) {
            return new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[Math.min(READ_CHUNK_SIZE, maxBytes)];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            if (read > maxBytes - total) {
                return null;
            }
            out.write(buffer, 0, read);
            total += read;
        }
        return out.toByteArray();
    }

    @Override
    public void close() {
        httpClient.close();
    }
}
