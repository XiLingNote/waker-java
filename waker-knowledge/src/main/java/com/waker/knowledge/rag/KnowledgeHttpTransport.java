package com.waker.knowledge.rag;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;

/**
 * Pluggable HTTP transport abstraction for L2/L3 remote knowledge providers.
 * Supports injectable {@link HttpClient} or custom mock transports for offline testing.
 */
@FunctionalInterface
public interface KnowledgeHttpTransport {

    HttpResponsePayload execute(HttpRequestPayload request);

    record HttpRequestPayload(String method, URI uri, Map<String, String> headers, String body, Duration timeout) {

        public HttpRequestPayload {
            method = Objects.requireNonNull(method, "method must not be null");
            uri = Objects.requireNonNull(uri, "uri must not be null");
            headers = headers == null ? Map.of() : Map.copyOf(headers);
            timeout = timeout == null || timeout.isNegative() || timeout.isZero() ? Duration.ofSeconds(10) : timeout;
        }
    }

    record HttpResponsePayload(int statusCode, String body) {}

    /**
     * Default JDK {@link HttpClient}-backed transport compatible with JDK 21 virtual threads (no synchronized blocks).
     */
    final class JdkHttpKnowledgeTransport implements KnowledgeHttpTransport {

        private final HttpClient httpClient;

        public JdkHttpKnowledgeTransport() {
            this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
        }

        public JdkHttpKnowledgeTransport(HttpClient httpClient) {
            this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
        }

        @Override
        public HttpResponsePayload execute(HttpRequestPayload request) {
            HttpRequest.Builder builder =
                    HttpRequest.newBuilder().uri(request.uri()).timeout(request.timeout());
            for (Map.Entry<String, String> header : request.headers().entrySet()) {
                if (header.getKey() != null && header.getValue() != null) {
                    builder.header(header.getKey(), header.getValue());
                }
            }
            if ("POST".equalsIgnoreCase(request.method())) {
                String body = request.body() == null ? "" : request.body();
                builder.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            } else {
                builder.GET();
            }

            try {
                HttpResponse<String> response =
                        httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                return new HttpResponsePayload(response.statusCode(), response.body() == null ? "" : response.body());
            } catch (HttpTimeoutException ex) {
                throw new WakerException(
                        ErrorCode.UPSTREAM_TIMEOUT,
                        "Knowledge provider request timed out: " + sanitizeUri(request.uri()),
                        ex);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new WakerException(
                        ErrorCode.UPSTREAM_ERROR,
                        "Knowledge provider request interrupted: " + sanitizeUri(request.uri()),
                        ex);
            } catch (IOException ex) {
                throw new WakerException(
                        ErrorCode.UPSTREAM_ERROR, "Knowledge provider I/O failure: " + sanitizeUri(request.uri()), ex);
            }
        }

        static String sanitizeUri(URI uri) {
            if (uri == null) {
                return "";
            }
            String scheme = uri.getScheme() == null ? "" : uri.getScheme() + "://";
            String host = uri.getHost() == null ? "" : uri.getHost();
            String port = uri.getPort() > 0 ? ":" + uri.getPort() : "";
            String path = uri.getPath() == null ? "" : uri.getPath();
            return scheme + host + port + path;
        }
    }
}
