package com.waker.server.channel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.lark.oapi.service.im.v1.model.P2MessageReceiveV1;
import com.waker.common.json.JsonUtils;
import com.waker.server.channel.bus.ChannelMessageBus;
import com.waker.server.channel.core.ChannelService;
import com.waker.server.channel.dingtalk.DingTalkStreamChannel;
import com.waker.server.channel.feishu.FeishuStreamChannel;
import com.waker.server.channel.feishu.FeishuStreamTransport;
import com.waker.server.channel.wechat.WechatApiClient;
import com.waker.server.channel.wechat.WechatQrLoginManager;
import com.waker.server.channel.wechat.WechatStreamChannel;
import com.waker.storage.channel.ChannelSecretCrypto;
import com.waker.storage.channel.InMemoryChannelConnectCodeRepository;
import com.waker.storage.channel.InMemoryChannelConnectionRepository;
import com.waker.storage.channel.InMemoryChannelRuntimeConfigRepository;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class ChannelGatewayServiceTest {

    @Test
    @SuppressWarnings("unchecked")
    void exposesFeishuProviderMetadataSavesMasksCredentialsAndIssuesConnectCode() {
        FeishuStreamTransport stubFeishuTransport = new FeishuStreamTransport() {
            private boolean connected;

            @Override
            public void start(String appId, String appSecret, Consumer<P2MessageReceiveV1> onMessage) {
                this.connected = true;
            }

            @Override
            public void stop() {
                this.connected = false;
            }

            @Override
            public boolean isConnected() {
                return connected;
            }

            @Override
            public String replyMessage(String messageId, String msgType, String contentJson) {
                return "om_reply";
            }

            @Override
            public String createMessage(String receiveIdType, String receiveId, String msgType, String contentJson) {
                return "om_create";
            }
        };

        WechatApiClient noopWechat = new WechatApiClient() {
            @Override
            public Map<String, Object> requestLoginQrCode(String baseUrl) {
                return Map.of();
            }

            @Override
            public Map<String, Object> requestLoginStatus(
                    String baseUrl, String qrcode, String verifyCode, Duration timeout) {
                return Map.of();
            }

            @Override
            public Map<String, Object> getUpdates(String baseUrl, String botToken, String cursor, Duration timeout) {
                return Map.of();
            }

            @Override
            public void sendTextMessage(
                    String baseUrl, String botToken, String toUserId, String contextToken, String text) {}
        };

        try (ChannelMessageBus bus = new ChannelMessageBus();
                ChannelService channelService = new ChannelService(bus)) {
            channelService.registerAdapter(new DingTalkStreamChannel(bus));
            channelService.registerAdapter(new FeishuStreamChannel(bus, stubFeishuTransport));
            channelService.registerAdapter(new WechatStreamChannel(bus, noopWechat));

            InMemoryChannelConnectionRepository connectionRepo = new InMemoryChannelConnectionRepository();
            InMemoryChannelConnectCodeRepository connectCodeRepo = new InMemoryChannelConnectCodeRepository();
            InMemoryChannelRuntimeConfigRepository runtimeConfigRepo = new InMemoryChannelRuntimeConfigRepository(
                    ChannelSecretCrypto.withKey("test-key-32-bytes-minimum"));

            ChannelGatewayService gateway = new ChannelGatewayService(
                    ChannelsProperties.defaults(),
                    channelService,
                    new WechatQrLoginManager(noopWechat),
                    connectionRepo,
                    connectCodeRepo,
                    runtimeConfigRepo,
                    null,
                    null);

            Map<String, Object> providersResp = gateway.listProviders("user-1");
            List<Map<String, Object>> providers = (List<Map<String, Object>>) providersResp.get("providers");
            assertEquals(
                    List.of("dingtalk", "feishu", "wechat"),
                    providers.stream().map(p -> p.get("provider")).toList());

            Map<String, Object> feishuBefore = providers.get(1);
            assertEquals("Feishu / Lark", feishuBefore.get("display_name"));
            assertFalse(((String) feishuBefore.get("description")).isBlank());
            assertEquals("binding_code", feishuBefore.get("auth_mode"));
            assertEquals(false, feishuBefore.get("configured"));
            List<Map<String, Object>> fields = (List<Map<String, Object>>) feishuBefore.get("credential_fields");
            assertEquals(
                    List.of("app_id", "app_secret", "allowed_users"),
                    fields.stream().map(f -> f.get("name")).toList());
            assertFalse(((String) fields.getFirst().get("placeholder")).isBlank());

            // Configure Feishu runtime credentials including optional allowed_users
            Map<String, Object> configured = gateway.configureRuntime(
                    "feishu",
                    Map.of(
                            "app_id", "cli_prod_001",
                            "app_secret", "fs-secret-value",
                            "allowed_users", "ou_alice,ou_bob"));
            assertEquals(true, configured.get("configured"));
            assertEquals(true, configured.get("running"));
            assertEquals(true, configured.get("connectable"));
            Map<String, String> maskedVals = (Map<String, String>) configured.get("credential_values");
            assertEquals("cli_prod_001", maskedVals.get("app_id"));
            assertEquals(ChannelSecretCrypto.MASKED_VALUE, maskedVals.get("app_secret"));
            assertEquals("ou_alice,ou_bob", maskedVals.get("allowed_users"));

            // Re-saving with masked app_secret preserves existing secret and updates allowed_users
            Map<String, Object> updated = gateway.configureRuntime(
                    "feishu",
                    Map.of(
                            "app_id", "cli_prod_001",
                            "app_secret", ChannelSecretCrypto.MASKED_VALUE,
                            "allowed_users", "ou_alice"));
            Map<String, String> updatedVals = (Map<String, String>) updated.get("credential_values");
            assertEquals("ou_alice", updatedVals.get("allowed_users"));
            assertEquals(ChannelSecretCrypto.MASKED_VALUE, updatedVals.get("app_secret"));

            // Generate /connect binding code for Feishu
            Map<String, Object> connectResp = gateway.createConnectCode("feishu", "user-1", "Ops Room");
            assertEquals("feishu", connectResp.get("provider"));
            assertEquals("binding_code", connectResp.get("mode"));
            assertNotNull(connectResp.get("code"));
            assertTrue(((String) connectResp.get("instruction")).contains("Feishu / Lark"));

            // listConnections masks app_secret in metadata
            connectionRepo.upsertConnected(
                    "user-1",
                    "feishu",
                    "ou_alice",
                    "Alice",
                    "oc_room_1",
                    "Ops Room",
                    "[]",
                    JsonUtils.toJson(Map.of("app_secret", "leak-me", "chat_type", "group")));
            Map<String, Object> connResp = gateway.listConnections("user-1");
            List<Map<String, Object>> conns = (List<Map<String, Object>>) connResp.get("connections");
            assertEquals(1, conns.size());
            Map<String, Object> meta = (Map<String, Object>) conns.getFirst().get("metadata");
            assertFalse(meta.containsKey("app_secret"));
            assertEquals("group", meta.get("chat_type"));
        }
    }
}
