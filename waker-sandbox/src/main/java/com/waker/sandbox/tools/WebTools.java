package com.waker.sandbox.tools;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.sandbox.Utf8ByteTruncator;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Controlled web fetch and pluggable web search tools protected by SSRF URL validation,
 * redirect target re-validation, bounded response streaming, and UTF-8 safe truncation.
 */
public final class WebTools {

    public static final int DEFAULT_MAX_FETCH_BYTES = 128 * 1024;
    public static final int DEFAULT_MAX_REDIRECTS = 5;
    private static final Duration DEFAULT_FETCH_TIMEOUT = Duration.ofSeconds(15);
    private static final Pattern HTML_TAG_PATTERN = Pattern.compile("<[^>]+>");
    private static final Pattern WHITESPACE_PATTERN = Pattern.compile("\\s+");

    public record WebSearchResult(String title, String url, String snippet) {}

    public record WebFetchResult(String url, int statusCode, String contentType, String content, boolean truncated) {}

    public record FetchResponse(int statusCode, String contentType, String locationHeader, byte[] body) {}

    @FunctionalInterface
    public interface HttpFetcher {
        FetchResponse fetch(URI uri, Duration timeout) throws IOException, InterruptedException;
    }

    @FunctionalInterface
    public interface WebSearchBackend {
        List<WebSearchResult> search(String query, int maxResults);
    }

    private final UrlSafetyValidator urlSafetyValidator;
    private final HttpFetcher httpFetcher;
    private final WebSearchBackend searchBackend;
    private final int maxFetchBytes;
    private final int maxRedirects;

    public WebTools(UrlSafetyValidator urlSafetyValidator) {
        this(urlSafetyValidator, (WebSearchBackend) null);
    }

    public WebTools(UrlSafetyValidator urlSafetyValidator, WebSearchBackend searchBackend) {
        this(urlSafetyValidator, defaultHttpClient(), searchBackend);
    }

    public WebTools(UrlSafetyValidator urlSafetyValidator, HttpClient httpClient, WebSearchBackend searchBackend) {
        this(
                urlSafetyValidator,
                createHttpClientFetcher(
                        Objects.requireNonNull(httpClient, "httpClient must not be null"), DEFAULT_MAX_FETCH_BYTES),
                searchBackend,
                DEFAULT_MAX_FETCH_BYTES,
                DEFAULT_MAX_REDIRECTS);
    }

    public WebTools(UrlSafetyValidator urlSafetyValidator, HttpFetcher httpFetcher, WebSearchBackend searchBackend) {
        this(urlSafetyValidator, httpFetcher, searchBackend, DEFAULT_MAX_FETCH_BYTES, DEFAULT_MAX_REDIRECTS);
    }

    public WebTools(
            UrlSafetyValidator urlSafetyValidator,
            HttpFetcher httpFetcher,
            WebSearchBackend searchBackend,
            int maxFetchBytes,
            int maxRedirects) {
        this.urlSafetyValidator = Objects.requireNonNull(urlSafetyValidator, "urlSafetyValidator must not be null");
        this.httpFetcher = Objects.requireNonNull(httpFetcher, "httpFetcher must not be null");
        this.searchBackend = searchBackend;
        if (maxFetchBytes <= 0) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "maxFetchBytes must be positive");
        }
        if (maxRedirects < 0) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "maxRedirects must be non-negative");
        }
        this.maxFetchBytes = maxFetchBytes;
        this.maxRedirects = maxRedirects;
    }

    public boolean hasSearchBackend() {
        return searchBackend != null;
    }

    public List<WebSearchResult> webSearch(String query, int maxResults) {
        if (query == null || query.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Search query must not be blank");
        }
        if (searchBackend == null) {
            throw new WakerException(ErrorCode.SERVICE_UNAVAILABLE, "Web search backend is not configured");
        }
        int clamped = Math.max(1, Math.min(maxResults <= 0 ? 5 : maxResults, 20));
        return searchBackend.search(query.trim(), clamped);
    }

    public WebFetchResult webFetch(String rawUrl) {
        URI currentUri = urlSafetyValidator.validatePublicHttpUrl(rawUrl);
        int redirects = 0;

        try {
            while (true) {
                FetchResponse response = httpFetcher.fetch(currentUri, DEFAULT_FETCH_TIMEOUT);
                int status = response.statusCode();
                if (isRedirectStatus(status)) {
                    Optional<String> location = Optional.ofNullable(response.locationHeader())
                            .map(String::trim)
                            .filter(loc -> !loc.isEmpty());
                    if (location.isPresent()) {
                        if (redirects >= maxRedirects) {
                            throw new WakerException(
                                    ErrorCode.UPSTREAM_ERROR, "Too many HTTP redirects (max=" + maxRedirects + ")");
                        }
                        URI nextCandidate = currentUri.resolve(location.get());
                        // Re-validate every redirect target against SSRF rules before issuing the next request.
                        currentUri = urlSafetyValidator.validatePublicHttpUrl(nextCandidate.toString());
                        redirects++;
                        continue;
                    }
                }

                String contentType = (response.contentType() == null
                                || response.contentType().isBlank())
                        ? "application/octet-stream"
                        : response.contentType();
                byte[] rawBody = response.body() == null ? new byte[0] : response.body();
                Utf8ByteTruncator.TruncationResult truncated = Utf8ByteTruncator.truncate(rawBody, maxFetchBytes);

                String bodyText;
                boolean wasTruncated = truncated.truncated();
                if (contentType.toLowerCase(Locale.ROOT).contains("html")) {
                    String rawText = truncated.text();
                    if (wasTruncated && rawText.endsWith(Utf8ByteTruncator.TRUNCATION_NOTICE)) {
                        String withoutNotice =
                                rawText.substring(0, rawText.length() - Utf8ByteTruncator.TRUNCATION_NOTICE.length());
                        bodyText = stripHtml(withoutNotice) + Utf8ByteTruncator.TRUNCATION_NOTICE;
                    } else {
                        bodyText = stripHtml(rawText);
                    }
                } else {
                    bodyText = truncated.text();
                }

                return new WebFetchResult(currentUri.toString(), status, contentType, bodyText, wasTruncated);
            }
        } catch (WakerException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new WakerException(ErrorCode.UPSTREAM_TIMEOUT, "Web fetch interrupted", ex);
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.UPSTREAM_ERROR, "Failed to fetch URL: " + ex.getMessage(), ex);
        }
    }

    private static HttpClient defaultHttpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public static HttpFetcher createHttpClientFetcher(HttpClient httpClient, int maxFetchBytes) {
        Objects.requireNonNull(httpClient, "httpClient must not be null");
        return (uri, timeout) -> {
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .timeout(timeout)
                    .header("User-Agent", "Waker-Java/1.0")
                    .GET()
                    .build();
            HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            byte[] bodyBytes;
            try (InputStream bodyStream = response.body()) {
                bodyBytes = readBounded(bodyStream, maxFetchBytes + 1);
            }
            String contentType = response.headers().firstValue("content-type").orElse("application/octet-stream");
            String location = response.headers().firstValue("location").orElse(null);
            return new FetchResponse(response.statusCode(), contentType, location, bodyBytes);
        };
    }

    private static byte[] readBounded(InputStream input, int limitBytes) throws IOException {
        if (input == null) {
            return new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int remaining = limitBytes;
        while (remaining > 0) {
            int read = input.read(buffer, 0, Math.min(buffer.length, remaining));
            if (read == -1) {
                break;
            }
            out.write(buffer, 0, read);
            remaining -= read;
        }
        return out.toByteArray();
    }

    private static boolean isRedirectStatus(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static String stripHtml(String html) {
        if (html == null || html.isEmpty()) {
            return "";
        }
        String withoutTags = HTML_TAG_PATTERN.matcher(html).replaceAll(" ");
        return WHITESPACE_PATTERN.matcher(withoutTags).replaceAll(" ").trim();
    }

    static byte[] utf8Bytes(String text) {
        return text == null ? new byte[0] : text.getBytes(StandardCharsets.UTF_8);
    }
}
