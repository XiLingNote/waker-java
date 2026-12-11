package com.waker.server.channel.wechat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.waker.common.json.JsonUtils;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Client interface for WeChat iLink QR login and long-polling Stream APIs.
 */
public interface WechatApiClient {

    String DEFAULT_BASE_URL = "https://ilinkai.weixin.qq.com";
    int DEFAULT_BOT_TYPE = 3;

    Map<String, Object> requestLoginQrCode(String baseUrl) throws IOException, InterruptedException;

    Map<String, Object> requestLoginStatus(String baseUrl, String qrcode, String verifyCode, Duration timeout)
            throws IOException, InterruptedException;

    Map<String, Object> getUpdates(String baseUrl, String botToken, String cursor, Duration timeout)
            throws IOException, InterruptedException;

    void sendTextMessage(String baseUrl, String botToken, String toUserId, String contextToken, String text)
            throws IOException, InterruptedException;

    default String sendTextMessageWithReceipt(
            String baseUrl, String botToken, String toUserId, String contextToken, String text)
            throws IOException, InterruptedException {
        sendTextMessage(baseUrl, botToken, toUserId, contextToken, text);
        return "wx-out-" + UUID.randomUUID();
    }

    /**
     * Default JDK 21 {@link HttpClient} implementation for WeChat iLink APIs.
     */
    final class HttpWechatApiClient implements WechatApiClient {

        private static final SecureRandom RANDOM = new SecureRandom();
        private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

        private final HttpClient httpClient =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

        @Override
        public Map<String, Object> requestLoginQrCode(String baseUrl) throws IOException, InterruptedException {
            String resolvedBase = normalizeBase(baseUrl);
            URI uri = URI.create(resolvedBase + "/ilink/bot/get_bot_qrcode?bot_type=" + DEFAULT_BOT_TYPE);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(uri)
                    .timeout(Duration.ofSeconds(15))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            ensureSuccess(resp);
            return parseJsonMap(resp.body());
        }

        @Override
        public Map<String, Object> requestLoginStatus(
                String baseUrl, String qrcode, String verifyCode, Duration timeout)
                throws IOException, InterruptedException {
            String resolvedBase = normalizeBase(baseUrl);
            StringBuilder url = new StringBuilder(resolvedBase)
                    .append("/ilink/bot/get_qrcode_status?qrcode=")
                    .append(URLEncoder.encode(qrcode, StandardCharsets.UTF_8));
            if (verifyCode != null && !verifyCode.isBlank()) {
                url.append("&verify_code=").append(URLEncoder.encode(verifyCode, StandardCharsets.UTF_8));
            }
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url.toString()))
                    .timeout(timeout == null ? Duration.ofSeconds(35) : timeout)
                    .header("iLink-App-ClientVersion", "1")
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            ensureSuccess(resp);
            return parseJsonMap(resp.body());
        }

        @Override
        public Map<String, Object> getUpdates(String baseUrl, String botToken, String cursor, Duration timeout)
                throws IOException, InterruptedException {
            String resolvedBase = normalizeBase(baseUrl);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("get_updates_buf", cursor == null ? "" : cursor);
            body.put("base_info", Map.of("channel_version", "1.0"));

            HttpRequest req = baseAuthedRequest(
                            resolvedBase + "/ilink/bot/getupdates",
                            botToken,
                            timeout == null ? Duration.ofSeconds(35) : timeout)
                    .POST(HttpRequest.BodyPublishers.ofString(JsonUtils.toJson(body)))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            ensureSuccess(resp);
            return parseJsonMap(resp.body());
        }

        @Override
        public void sendTextMessage(String baseUrl, String botToken, String toUserId, String contextToken, String text)
                throws IOException, InterruptedException {
            sendTextMessageWithReceipt(baseUrl, botToken, toUserId, contextToken, text);
        }

        @Override
        public String sendTextMessageWithReceipt(
                String baseUrl, String botToken, String toUserId, String contextToken, String text)
                throws IOException, InterruptedException {
            String resolvedBase = normalizeBase(baseUrl);
            String clientId = "wkr-" + UUID.randomUUID();
            Map<String, Object> textItem = Map.of("type", 1, "text_item", Map.of("text", text == null ? "" : text));
            Map<String, Object> msg = new LinkedHashMap<>();
            msg.put("from_user_id", "");
            msg.put("to_user_id", toUserId);
            msg.put("client_id", clientId);
            msg.put("message_type", 2);
            msg.put("message_state", 2);
            if (contextToken != null && !contextToken.isBlank()) {
                msg.put("context_token", contextToken);
            }
            msg.put("item_list", List.of(textItem));

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("msg", msg);
            payload.put("base_info", Map.of("channel_version", "1.0"));

            HttpRequest req = baseAuthedRequest(
                            resolvedBase + "/ilink/bot/sendmessage", botToken, Duration.ofSeconds(15))
                    .POST(HttpRequest.BodyPublishers.ofString(JsonUtils.toJson(payload)))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            ensureSuccess(resp);
            return clientId;
        }

        private HttpRequest.Builder baseAuthedRequest(String url, String botToken, Duration timeout) {
            String uin = Base64.getEncoder()
                    .encodeToString(Long.toUnsignedString(RANDOM.nextInt() & 0xFFFFFFFFL)
                            .getBytes(StandardCharsets.UTF_8));
            return HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(timeout)
                    .header("Content-Type", "application/json; charset=UTF-8")
                    .header("AuthorizationType", "ilink_bot_token")
                    .header("Authorization", "Bearer " + botToken)
                    .header("X-WECHAT-UIN", uin);
        }

        private static String normalizeBase(String baseUrl) {
            if (baseUrl == null || baseUrl.isBlank()) {
                return DEFAULT_BASE_URL;
            }
            return baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        }

        private static void ensureSuccess(HttpResponse<String> resp) throws IOException {
            if (resp.statusCode() >= 400) {
                throw new IOException("WeChat iLink API returned HTTP " + resp.statusCode());
            }
        }

        private static Map<String, Object> parseJsonMap(String body) {
            if (body == null || body.isBlank()) {
                return Map.of();
            }
            return JsonUtils.fromJson(body, MAP_TYPE);
        }
    }
}
