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
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Transport abstraction wrapping the official DingTalk Java Stream SDK ({@code app-stream-client})
 * and outbound webhook delivery.
 */
public interface DingTalkStreamTransport {

    String BOT_MESSAGE_TOPIC = "/v1.0/im/bot/messages/get";

    void start(String clientId, String clientSecret, Consumer<ChatbotMessage> onMessage) throws Exception;

    void stop();

    boolean isConnected();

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
     * Default production transport backed by DingTalk's official {@link OpenDingTalkStreamClientBuilder}.
     */
    final class SdkTransport implements DingTalkStreamTransport {

        private static final Logger log = LoggerFactory.getLogger(SdkTransport.class);

        private final HttpClient httpClient =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
        private volatile OpenDingTalkClient client;
        private volatile boolean connected;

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
                throw new IllegalStateException(
                        "DingTalk sessionWebhook reply returned status=" + response.statusCode());
            }
            String body = response.body();
            if (body != null && !body.isBlank()) {
                try {
                    JsonNode json = JsonUtils.readTree(body);
                    String msgId = json.path("processQueryKey").asText("");
                    if (msgId.isBlank()) {
                        msgId = json.path("msgId").asText("");
                    }
                    if (!msgId.isBlank()) {
                        return msgId;
                    }
                } catch (Exception ignored) {
                    // Non-JSON or simple ACK body
                }
            }
            return "dt-out-" + UUID.randomUUID();
        }
    }
}
