package com.waker.runtime.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.sandbox.tools.UrlSafetyValidator;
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
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Virtual-thread-safe {@link java.net.http.HttpClient} implementation of {@link ImageGenerationClient}
 * supporting OpenAI-compatible ({@code /images/generations}) and Gemini ({@code :generateContent}) APIs.
 */
public class HttpImageGenerationClient implements ImageGenerationClient {

    public static final int MAX_IMAGE_BYTES = 20 * 1024 * 1024;
    private static final int MAX_JSON_RESPONSE_BYTES = 32 * 1024 * 1024;
    private static final int MAX_REDIRECTS = 5;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(15);

    private static final Logger log = LoggerFactory.getLogger(HttpImageGenerationClient.class);

    private final HttpClient httpClient;
    private final UrlSafetyValidator urlSafetyValidator;

    public HttpImageGenerationClient() {
        this(
                HttpClient.newBuilder()
                        .connectTimeout(CONNECT_TIMEOUT)
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build(),
                new UrlSafetyValidator());
    }

    public HttpImageGenerationClient(HttpClient httpClient, UrlSafetyValidator urlSafetyValidator) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
        this.urlSafetyValidator = Objects.requireNonNull(urlSafetyValidator, "urlSafetyValidator must not be null");
    }

    @Override
    public GeneratedImage generate(String prompt, String size, ImageGenerationProperties properties) {
        Objects.requireNonNull(properties, "properties must not be null");
        if (prompt == null || prompt.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Image generation prompt must not be blank");
        }
        if (!properties.isConfigured()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Image generation is not configured");
        }

        String normalizedPrompt = prompt.trim();
        String effectiveSize = (size == null || size.isBlank()) ? properties.defaultSize() : size.trim();
        String provider = properties.provider().toLowerCase(Locale.ROOT);

        log.debug(
                "Invoking image generation provider={}, model={}, size={}",
                provider,
                properties.model(),
                effectiveSize);

        return switch (provider) {
            case "openai" -> generateOpenAi(normalizedPrompt, effectiveSize, properties);
            case "gemini" -> generateGemini(normalizedPrompt, properties);
            default -> throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT, "Unsupported image generation provider: " + properties.provider());
        };
    }

    private GeneratedImage generateOpenAi(String prompt, String size, ImageGenerationProperties properties) {
        String endpoint = stripTrailingSlash(properties.baseUrl()) + "/images/generations";
        URI endpointUri = parseUri(endpoint);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", properties.model());
        payload.put("prompt", prompt);
        payload.put("n", 1);
        payload.put("size", size);

        HttpRequest request = HttpRequest.newBuilder(endpointUri)
                .timeout(Duration.ofSeconds(properties.timeoutSeconds()))
                .header("Authorization", "Bearer " + properties.apiKey())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JsonUtils.toJson(payload), StandardCharsets.UTF_8))
                .build();

        String responseBody = sendJsonRequest(request, "openai");
        JsonNode root = parseJson(responseBody, "openai");
        JsonNode dataNode = root.path("data");
        if (!dataNode.isArray() || dataNode.isEmpty()) {
            throw new WakerException(ErrorCode.UPSTREAM_ERROR, "OpenAI image response missing data[0]");
        }

        JsonNode item = dataNode.get(0);
        String revisedPrompt = firstNonBlank(textField(item, "revised_prompt"));

        String base64Payload = firstNonBlank(textField(item, "b64_json"), textField(item, "image_base64"));
        if (base64Payload != null) {
            byte[] imageBytes = decodeAndValidateImageBase64(base64Payload);
            String mimeType = firstNonBlank(textField(item, "mime_type"), detectImageMimeType(imageBytes));
            return new GeneratedImage(imageBytes, mimeType, revisedPrompt);
        }

        String imageUrl = textField(item, "url");
        if (imageUrl != null) {
            DownloadedImage downloaded = downloadImageSafely(imageUrl, Duration.ofSeconds(properties.timeoutSeconds()));
            String mimeType = firstNonBlank(downloaded.mimeType(), detectImageMimeType(downloaded.bytes()));
            return new GeneratedImage(downloaded.bytes(), mimeType, revisedPrompt);
        }

        throw new WakerException(
                ErrorCode.UPSTREAM_ERROR, "OpenAI image response contains neither b64_json/image_base64 nor url");
    }

    private GeneratedImage generateGemini(String prompt, ImageGenerationProperties properties) {
        String encodedModel = URLEncoder.encode(properties.model(), StandardCharsets.UTF_8);
        String encodedKey = URLEncoder.encode(properties.apiKey(), StandardCharsets.UTF_8);
        String endpoint = stripTrailingSlash(properties.baseUrl())
                + "/v1beta/models/"
                + encodedModel
                + ":generateContent?key="
                + encodedKey;
        URI endpointUri = parseUri(endpoint);

        Map<String, Object> part = Map.of("text", prompt);
        Map<String, Object> content = Map.of("parts", List.of(part));
        Map<String, Object> generationConfig = Map.of("responseModalities", List.of("TEXT", "IMAGE"));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("contents", List.of(content));
        payload.put("generationConfig", generationConfig);

        HttpRequest request = HttpRequest.newBuilder(endpointUri)
                .timeout(Duration.ofSeconds(properties.timeoutSeconds()))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JsonUtils.toJson(payload), StandardCharsets.UTF_8))
                .build();

        String responseBody = sendJsonRequest(request, "gemini");
        JsonNode root = parseJson(responseBody, "gemini");
        JsonNode candidates = root.path("candidates");
        if (!candidates.isArray() || candidates.isEmpty()) {
            throw new WakerException(ErrorCode.UPSTREAM_ERROR, "Gemini image response missing candidates[0]");
        }

        JsonNode parts = candidates.get(0).path("content").path("parts");
        if (!parts.isArray() || parts.isEmpty()) {
            throw new WakerException(ErrorCode.UPSTREAM_ERROR, "Gemini image response missing content parts");
        }

        byte[] imageBytes = null;
        String mimeType = null;
        String revisedPrompt = null;

        for (JsonNode candidatePart : parts) {
            if (candidatePart == null || !candidatePart.isObject()) {
                continue;
            }
            if (revisedPrompt == null) {
                revisedPrompt = textField(candidatePart, "text");
            }
            if (imageBytes == null) {
                JsonNode inlineData = candidatePart.has("inlineData")
                        ? candidatePart.get("inlineData")
                        : candidatePart.get("inline_data");
                if (inlineData != null && inlineData.isObject()) {
                    String data = textField(inlineData, "data");
                    if (data != null) {
                        imageBytes = decodeAndValidateImageBase64(data);
                        mimeType = firstNonBlank(
                                textField(inlineData, "mimeType"),
                                textField(inlineData, "mime_type"),
                                detectImageMimeType(imageBytes));
                    }
                }
            }
        }

        if (imageBytes == null) {
            throw new WakerException(ErrorCode.UPSTREAM_ERROR, "Gemini response did not include inlineData image");
        }
        return new GeneratedImage(imageBytes, mimeType, revisedPrompt);
    }

    private String sendJsonRequest(HttpRequest request, String providerName) {
        HttpResponse<InputStream> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new WakerException(
                    ErrorCode.UPSTREAM_TIMEOUT, "Image generation request interrupted for provider " + providerName);
        } catch (IOException ex) {
            throw new WakerException(
                    ErrorCode.UPSTREAM_ERROR,
                    "Image generation request failed for provider " + providerName + ": " + ex.getMessage());
        }

        int status = response.statusCode();
        byte[] rawBody = readLimitedBytes(response.body(), MAX_JSON_RESPONSE_BYTES, "Image generation API response");
        String bodyText = new String(rawBody, StandardCharsets.UTF_8);

        if (status < 200 || status >= 300) {
            String snippet = truncateForError(bodyText, 400);
            throw new WakerException(
                    ErrorCode.UPSTREAM_ERROR,
                    "Image generation provider " + providerName + " returned HTTP " + status
                            + (snippet.isEmpty() ? "" : ": " + snippet));
        }
        return bodyText;
    }

    private DownloadedImage downloadImageSafely(String initialUrl, Duration timeout) {
        String currentUrl = initialUrl;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            URI safeUri = urlSafetyValidator.validatePublicHttpUrl(currentUrl);
            HttpRequest request = HttpRequest.newBuilder(safeUri)
                    .GET()
                    .timeout(timeout)
                    .header("Accept", "image/*, */*;q=0.8")
                    .build();

            HttpResponse<InputStream> response;
            try {
                response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new WakerException(ErrorCode.UPSTREAM_TIMEOUT, "Image download interrupted");
            } catch (IOException ex) {
                throw new WakerException(ErrorCode.UPSTREAM_ERROR, "Failed to download generated image", ex);
            }

            int status = response.statusCode();
            if (isRedirect(status)) {
                closeQuietly(response.body());
                String location = response.headers().firstValue("Location").orElse(null);
                if (location == null || location.isBlank()) {
                    throw new WakerException(
                            ErrorCode.UPSTREAM_ERROR, "Image download redirect missing Location header: " + status);
                }
                if (hop == MAX_REDIRECTS) {
                    throw new WakerException(
                            ErrorCode.UPSTREAM_ERROR,
                            "Image download exceeded maximum redirects (" + MAX_REDIRECTS + ")");
                }
                currentUrl = safeUri.resolve(location.trim()).toString();
                continue;
            }

            if (status < 200 || status >= 300) {
                closeQuietly(response.body());
                throw new WakerException(ErrorCode.UPSTREAM_ERROR, "Image download returned HTTP " + status);
            }

            byte[] bytes = readLimitedBytes(response.body(), MAX_IMAGE_BYTES, "Generated image");
            validateImageBytes(bytes);
            String contentType = response.headers()
                    .firstValue("Content-Type")
                    .map(HttpImageGenerationClient::normalizeContentType)
                    .orElse(null);
            return new DownloadedImage(bytes, contentType);
        }
        throw new WakerException(ErrorCode.UPSTREAM_ERROR, "Image download exceeded maximum redirects");
    }

    private static byte[] decodeAndValidateImageBase64(String rawBase64) {
        String cleaned = stripDataUriPrefix(rawBase64).trim();
        if (cleaned.isEmpty()) {
            throw new WakerException(ErrorCode.UPSTREAM_ERROR, "Generated image base64 payload is empty");
        }
        byte[] decoded;
        try {
            decoded = Base64.getMimeDecoder().decode(cleaned);
        } catch (IllegalArgumentException ex) {
            throw new WakerException(ErrorCode.UPSTREAM_ERROR, "Failed to decode generated image base64 payload", ex);
        }
        validateImageBytes(decoded);
        return decoded;
    }

    private static void validateImageBytes(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw new WakerException(ErrorCode.UPSTREAM_ERROR, "Generated image payload is empty");
        }
        if (bytes.length > MAX_IMAGE_BYTES) {
            throw new WakerException(
                    ErrorCode.UPSTREAM_ERROR,
                    "Generated image exceeds maximum allowed size of " + MAX_IMAGE_BYTES + " bytes");
        }
    }

    private static byte[] readLimitedBytes(InputStream in, int maxBytes, String label) {
        if (in == null) {
            return new byte[0];
        }
        try (in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new WakerException(
                            ErrorCode.UPSTREAM_ERROR,
                            label + " exceeds maximum allowed size of " + maxBytes + " bytes");
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.UPSTREAM_ERROR, "Failed to read " + label, ex);
        }
    }

    private static JsonNode parseJson(String body, String providerName) {
        try {
            return JsonUtils.readTree(body);
        } catch (WakerException ex) {
            throw new WakerException(
                    ErrorCode.UPSTREAM_ERROR, "Invalid JSON response from image provider " + providerName, ex);
        }
    }

    private static URI parseUri(String rawUrl) {
        try {
            return URI.create(rawUrl);
        } catch (IllegalArgumentException ex) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Invalid image generation endpoint URL", ex);
        }
    }

    private static String stripTrailingSlash(String value) {
        String trimmed = value.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String stripDataUriPrefix(String value) {
        int commaIdx = value.indexOf(',');
        if (value.startsWith("data:") && commaIdx > 0) {
            return value.substring(commaIdx + 1);
        }
        return value;
    }

    private static String normalizeContentType(String headerValue) {
        if (headerValue == null || headerValue.isBlank()) {
            return null;
        }
        int semicolon = headerValue.indexOf(';');
        String mediaType = (semicolon >= 0 ? headerValue.substring(0, semicolon) : headerValue)
                .trim()
                .toLowerCase(Locale.ROOT);
        return mediaType.startsWith("image/") ? mediaType : null;
    }

    static String detectImageMimeType(byte[] bytes) {
        if (bytes != null && bytes.length >= 12) {
            if (bytes[0] == (byte) 0x89
                    && bytes[1] == (byte) 0x50
                    && bytes[2] == (byte) 0x4E
                    && bytes[3] == (byte) 0x47) {
                return "image/png";
            }
            if (bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xD8 && bytes[2] == (byte) 0xFF) {
                return "image/jpeg";
            }
            if (bytes[0] == 'R'
                    && bytes[1] == 'I'
                    && bytes[2] == 'F'
                    && bytes[3] == 'F'
                    && bytes[8] == 'W'
                    && bytes[9] == 'E'
                    && bytes[10] == 'B'
                    && bytes[11] == 'P') {
                return "image/webp";
            }
            if (bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == '8') {
                return "image/gif";
            }
        }
        return "image/png";
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static void closeQuietly(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
                // ignore
            }
        }
    }

    private static String textField(JsonNode node, String field) {
        if (node == null || !node.has(field)) {
            return null;
        }
        JsonNode value = node.get(field);
        if (value == null || value.isNull() || !value.isTextual()) {
            return null;
        }
        String text = value.asText().trim();
        return text.isEmpty() ? null : text;
    }

    private static String firstNonBlank(String... candidates) {
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank()) {
                return candidate.trim();
            }
        }
        return null;
    }

    private static String truncateForError(String text, int maxChars) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String singleLine = text.replaceAll("\\s+", " ").trim();
        if (singleLine.length() <= maxChars) {
            return singleLine;
        }
        return singleLine.substring(0, maxChars) + "...";
    }

    private record DownloadedImage(byte[] bytes, String mimeType) {}
}
