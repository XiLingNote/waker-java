package com.waker.server.channel.dingtalk;

import com.dingtalk.open.app.api.OpenDingTalkClient;
import com.dingtalk.open.app.api.OpenDingTalkStreamClientBuilder;
import com.dingtalk.open.app.api.callback.OpenDingTalkCallbackListener;
import com.dingtalk.open.app.api.models.bot.ChatbotMessage;
import com.dingtalk.open.app.api.security.AuthClientCredential;
import com.fasterxml.jackson.databind.JsonNode;
import com.waker.common.json.JsonUtils;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Transport abstraction wrapping the official DingTalk Java Stream SDK ({@code app-stream-client})
 * and outbound webhook / OpenAPI delivery.
 */
public interface DingTalkStreamTransport {

    String BOT_MESSAGE_TOPIC = "/v1.0/im/bot/messages/get";

    void start(String clientId, String clientSecret, Consumer<ChatbotMessage> onMessage) throws Exception;

    void stop();

    boolean isConnected();

    default boolean supportsOpenApi() {
        return false;
    }

    default String sendOpenApiUserMarkdownWithReceipt(
            String clientId, String clientSecret, String userId, String title, String markdownText) throws Exception {
        throw new UnsupportedOperationException("OpenAPI user send not supported");
    }

    default String sendOpenApiGroupMarkdownWithReceipt(
            String clientId, String clientSecret, String openConversationId, String title, String markdownText)
            throws Exception {
        throw new UnsupportedOperationException("OpenAPI group send not supported");
    }

    void sendWebhookMarkdown(String sessionWebhook, String title, String markdownText) throws Exception;

    /**
     * Dispatches a webhook markdown message and returns a delivery receipt ID when available.
     */
    default String sendWebhookMarkdownWithReceipt(String sessionWebhook, String title, String markdownText)
            throws Exception {
        sendWebhookMarkdown(sessionWebhook, title, markdownText);
        return "dt-out-" + UUID.randomUUID();
    }

    /**
     * Default production transport backed by DingTalk's official {@link OpenDingTalkStreamClientBuilder}
     * and DingTalk OpenAPI v1.0 endpoints.
     */
    final class SdkTransport implements DingTalkStreamTransport {

        private static final Logger log = LoggerFactory.getLogger(SdkTransport.class);
        private static final String DEFAULT_OPENAPI_BASE_URL = "https://api.dingtalk.com";
        private static final String OAUTH_TOKEN_PATH = "/v1.0/oauth2/accessToken";
        private static final String OTO_MESSAGES_PATH = "/v1.0/robot/oToMessages/batchSend";
        private static final String GROUP_MESSAGES_PATH = "/v1.0/robot/groupMessages/send";
        private static final Duration TOKEN_REFRESH_MARGIN = Duration.ofMinutes(5);
        private static final long DEFAULT_TOKEN_EXPIRES_SECONDS = 7200L;

        private record CachedAccessToken(String accessToken, Instant expiresAt) {
            boolean isUsable(Instant now) {
                return accessToken != null
                        && !accessToken.isBlank()
                        && expiresAt != null
                        && expiresAt.isAfter(now.plus(TOKEN_REFRESH_MARGIN));
            }
        }

        private final HttpClient httpClient;
        private final String openApiBaseUrl;
        private final Clock clock;
        private final ReentrantLock tokenLock = new ReentrantLock();
        private final Map<String, CachedAccessToken> tokenCache = new ConcurrentHashMap<>();
        private volatile OpenDingTalkClient client;
        private volatile boolean connected;

        public SdkTransport() {
            this(
                    HttpClient.newBuilder()
                            .connectTimeout(Duration.ofSeconds(15))
                            .build(),
                    DEFAULT_OPENAPI_BASE_URL,
                    Clock.systemUTC());
        }

        public SdkTransport(HttpClient httpClient, String openApiBaseUrl, Clock clock) {
            this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
            String trimmedBase = (openApiBaseUrl == null || openApiBaseUrl.isBlank())
                    ? DEFAULT_OPENAPI_BASE_URL
                    : openApiBaseUrl.trim();
            this.openApiBaseUrl =
                    trimmedBase.endsWith("/") ? trimmedBase.substring(0, trimmedBase.length() - 1) : trimmedBase;
            this.clock = clock == null ? Clock.systemUTC() : clock;
        }

        @Override
        public boolean supportsOpenApi() {
            return true;
        }

        @Override
        public void start(String clientId, String clientSecret, Consumer<ChatbotMessage> onMessage) throws Exception {
            Objects.requireNonNull(onMessage, "onMessage must not be null");
            OpenDingTalkCallbackListener<ChatbotMessage, Void> listener = message -> {
                if (message != null) {
                    onMessage.accept(message);
                }
                return null;
            };
            OpenDingTalkClient built = OpenDingTalkStreamClientBuilder.custom()
                    .credential(new AuthClientCredential(clientId, clientSecret))
                    .registerCallbackListener(BOT_MESSAGE_TOPIC, listener)
                    .build();
            built.start();
            this.client = built;
            this.connected = true;
            log.info("DingTalk Stream SDK client started");
        }

        @Override
        public void stop() {
            OpenDingTalkClient current = this.client;
            this.client = null;
            this.connected = false;
            tokenCache.clear();
            if (current != null) {
                try {
                    current.stop();
                } catch (Exception ex) {
                    log.warn("Error stopping DingTalk Stream SDK client", ex);
                }
            }
        }

        @Override
        public boolean isConnected() {
            return connected;
        }

        @Override
        public String sendOpenApiUserMarkdownWithReceipt(
                String clientId, String clientSecret, String userId, String title, String markdownText)
                throws Exception {
            if (clientId == null || clientId.isBlank() || clientSecret == null || clientSecret.isBlank()) {
                throw new IllegalStateException("Missing DingTalk client_id or client_secret for OpenAPI push");
            }
            String targetUserId = userId == null ? "" : userId.trim();
            if (targetUserId.isEmpty()) {
                throw new IllegalStateException("Missing DingTalk userId for OpenAPI oToMessages/batchSend");
            }
            String accessToken = fetchAccessToken(clientId.trim(), clientSecret.trim());

            Map<String, Object> msgParam = new LinkedHashMap<>();
            msgParam.put("title", title == null || title.isBlank() ? "Waker" : title);
            msgParam.put("text", markdownText == null ? "" : markdownText);

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("robotCode", clientId.trim());
            payload.put("userIds", List.of(targetUserId));
            payload.put("msgKey", "sampleMarkdown");
            payload.put("msgParam", JsonUtils.toJson(msgParam));

            HttpResponse<String> response = postOpenApi(OTO_MESSAGES_PATH, accessToken, payload);
            if (response.statusCode() >= 400) {
                maybeEvictTokenOnAuthError(clientId.trim(), response.statusCode(), response.body());
                throw new IllegalStateException("DingTalk oToMessages/batchSend returned status="
                        + response.statusCode()
                        + formatBodySuffix(response.body()));
            }
            JsonNode json = parseJsonResponse(response.body(), "DingTalk oToMessages/batchSend");
            checkOpenApiErrorFields(json, clientId.trim(), "DingTalk oToMessages/batchSend");
            if (containsString(json.get("invalidStaffIdList"), targetUserId)) {
                throw new IllegalStateException("DingTalk invalidStaffId: " + targetUserId);
            }
            if (containsString(json.get("flowControlledStaffIdList"), targetUserId)) {
                throw new IllegalStateException("DingTalk flow controlled for staffId: " + targetUserId);
            }
            String processQueryKey = json.path("processQueryKey").asText("").trim();
            if (processQueryKey.isEmpty()) {
                throw new IllegalStateException("DingTalk OpenAPI returned empty processQueryKey");
            }
            return processQueryKey;
        }

        @Override
        public String sendOpenApiGroupMarkdownWithReceipt(
                String clientId, String clientSecret, String openConversationId, String title, String markdownText)
                throws Exception {
            if (clientId == null || clientId.isBlank() || clientSecret == null || clientSecret.isBlank()) {
                throw new IllegalStateException("Missing DingTalk client_id or client_secret for OpenAPI push");
            }
            String targetChatId = openConversationId == null ? "" : openConversationId.trim();
            if (targetChatId.isEmpty()) {
                throw new IllegalStateException("Missing DingTalk openConversationId for OpenAPI groupMessages/send");
            }
            String accessToken = fetchAccessToken(clientId.trim(), clientSecret.trim());

            Map<String, Object> msgParam = new LinkedHashMap<>();
            msgParam.put("title", title == null || title.isBlank() ? "Waker" : title);
            msgParam.put("text", markdownText == null ? "" : markdownText);

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("robotCode", clientId.trim());
            payload.put("openConversationId", targetChatId);
            payload.put("msgKey", "sampleMarkdown");
            payload.put("msgParam", JsonUtils.toJson(msgParam));

            HttpResponse<String> response = postOpenApi(GROUP_MESSAGES_PATH, accessToken, payload);
            if (response.statusCode() >= 400) {
                maybeEvictTokenOnAuthError(clientId.trim(), response.statusCode(), response.body());
                throw new IllegalStateException("DingTalk groupMessages/send returned status="
                        + response.statusCode()
                        + formatBodySuffix(response.body()));
            }
            JsonNode json = parseJsonResponse(response.body(), "DingTalk groupMessages/send");
            checkOpenApiErrorFields(json, clientId.trim(), "DingTalk groupMessages/send");
            String processQueryKey = json.path("processQueryKey").asText("").trim();
            if (processQueryKey.isEmpty()) {
                throw new IllegalStateException("DingTalk OpenAPI returned empty processQueryKey");
            }
            return processQueryKey;
        }

        private String fetchAccessToken(String clientId, String clientSecret) throws Exception {
            Instant now = clock.instant();
            CachedAccessToken cached = tokenCache.get(clientId);
            if (cached != null && cached.isUsable(now)) {
                return cached.accessToken();
            }
            tokenLock.lock();
            try {
                now = clock.instant();
                cached = tokenCache.get(clientId);
                if (cached != null && cached.isUsable(now)) {
                    return cached.accessToken();
                }
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("appKey", clientId);
                body.put("appSecret", clientSecret);

                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(openApiBaseUrl + OAUTH_TOKEN_PATH))
                        .timeout(Duration.ofSeconds(15))
                        .header("Content-Type", "application/json; charset=UTF-8")
                        .POST(HttpRequest.BodyPublishers.ofString(JsonUtils.toJson(body)))
                        .build();
                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() >= 400) {
                    throw new IllegalStateException("DingTalk oauth2/accessToken returned status="
                            + response.statusCode()
                            + formatBodySuffix(response.body()));
                }
                JsonNode json = parseJsonResponse(response.body(), "DingTalk oauth2/accessToken");
                String accessToken = json.path("accessToken").asText("").trim();
                if (accessToken.isEmpty()) {
                    throw new IllegalStateException("DingTalk oauth2/accessToken returned empty accessToken");
                }
                long expireIn = json.has("expireIn") && json.get("expireIn").isNumber()
                        ? json.get("expireIn").asLong()
                        : DEFAULT_TOKEN_EXPIRES_SECONDS;
                if (expireIn <= 0) {
                    expireIn = DEFAULT_TOKEN_EXPIRES_SECONDS;
                }
                tokenCache.put(clientId, new CachedAccessToken(accessToken, now.plusSeconds(expireIn)));
                return accessToken;
            } finally {
                tokenLock.unlock();
            }
        }

        private HttpResponse<String> postOpenApi(String path, String accessToken, Map<String, Object> payload)
                throws Exception {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(openApiBaseUrl + path))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json; charset=UTF-8")
                    .header("x-acs-dingtalk-access-token", accessToken)
                    .POST(HttpRequest.BodyPublishers.ofString(JsonUtils.toJson(payload)))
                    .build();
            return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        }

        private void maybeEvictTokenOnAuthError(String clientId, int statusCode, String body) {
            if (statusCode == 401 || (body != null && body.contains("InvalidAuthentication"))) {
                tokenCache.remove(clientId);
            }
        }

        private void checkOpenApiErrorFields(JsonNode json, String clientId, String action) {
            if (json.has("errcode") && json.get("errcode").isNumber()) {
                int errcode = json.get("errcode").asInt();
                if (errcode != 0) {
                    String errmsg = json.path("errmsg").asText("").trim();
                    throw new IllegalStateException(
                            action + " error: errcode=" + errcode + ", errmsg=" + truncate(errmsg, 200));
                }
            }
            if (json.hasNonNull("code")) {
                String code = json.get("code").asText("").trim();
                if (!code.isEmpty() && !"0".equals(code) && !"OK".equalsIgnoreCase(code)) {
                    if ("InvalidAuthentication".equalsIgnoreCase(code)) {
                        tokenCache.remove(clientId);
                    }
                    String message = json.path("message").asText("").trim();
                    throw new IllegalStateException(
                            action + " error: code=" + code + ", message=" + truncate(message, 200));
                }
            }
        }

        private static JsonNode parseJsonResponse(String body, String action) {
            if (body == null || body.isBlank()) {
                throw new IllegalStateException(action + " returned empty response body");
            }
            try {
                JsonNode node = JsonUtils.readTree(body);
                if (node == null || !node.isObject()) {
                    throw new IllegalStateException(action + " returned non-object JSON response");
                }
                return node;
            } catch (IllegalStateException ex) {
                throw ex;
            } catch (Exception ex) {
                throw new IllegalStateException(action + " returned unparseable JSON response", ex);
            }
        }

        private static boolean containsString(JsonNode arrayNode, String target) {
            if (arrayNode == null || !arrayNode.isArray() || target == null) {
                return false;
            }
            for (JsonNode item : arrayNode) {
                if (item != null && target.equals(item.asText("").trim())) {
                    return true;
                }
            }
            return false;
        }

        private static String formatBodySuffix(String body) {
            if (body == null || body.isBlank()) {
                return "";
            }
            return " body=" + truncate(body.replaceAll("[\\r\\n]+", " ").trim(), 240);
        }

        private static String truncate(String value, int maxLen) {
            if (value == null) {
                return "";
            }
            return value.length() <= maxLen ? value : value.substring(0, maxLen) + "...";
        }

        @Override
        public void sendWebhookMarkdown(String sessionWebhook, String title, String markdownText) throws Exception {
            sendWebhookMarkdownWithReceipt(sessionWebhook, title, markdownText);
        }

        @Override
        public String sendWebhookMarkdownWithReceipt(String sessionWebhook, String title, String markdownText)
                throws Exception {
            if (sessionWebhook == null || sessionWebhook.isBlank()) {
                return "";
            }
            Map<String, Object> markdown = new LinkedHashMap<>();
            markdown.put("title", title == null || title.isBlank() ? "Waker" : title);
            markdown.put("text", markdownText == null ? "" : markdownText);

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("msgtype", "markdown");
            payload.put("markdown", markdown);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(sessionWebhook))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json; charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString(JsonUtils.toJson(payload)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 400) {
                throw new IllegalStateException("DingTalk sessionWebhook reply returned status="
                        + response.statusCode()
                        + formatBodySuffix(response.body()));
            }
            String body = response.body();
            if (body != null && !body.isBlank()) {
                JsonNode json = null;
                try {
                    json = JsonUtils.readTree(body);
                } catch (Exception ignored) {
                    // Non-JSON ACK body carries no receipt ID
                }
                if (json != null && json.isObject()) {
                    if (json.has("errcode") && json.get("errcode").isNumber()) {
                        int errcode = json.get("errcode").asInt();
                        if (errcode != 0) {
                            String errmsg = json.path("errmsg").asText("").trim();
                            throw new IllegalStateException(
                                    "DingTalk sessionWebhook error: errcode=" + errcode + ", errmsg=" + errmsg);
                        }
                    }
                    String msgId = json.path("processQueryKey").asText("").trim();
                    if (msgId.isEmpty()) {
                        msgId = json.path("msgId").asText("").trim();
                    }
                    if (!msgId.isEmpty()) {
                        return msgId;
                    }
                }
            }
            return "";
        }
    }
}
