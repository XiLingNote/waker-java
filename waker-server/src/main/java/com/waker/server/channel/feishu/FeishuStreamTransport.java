package com.waker.server.channel.feishu;

import com.lark.oapi.Client;
import com.lark.oapi.event.EventDispatcher;
import com.lark.oapi.service.im.ImService;
import com.lark.oapi.service.im.v1.model.CreateMessageReq;
import com.lark.oapi.service.im.v1.model.CreateMessageReqBody;
import com.lark.oapi.service.im.v1.model.CreateMessageResp;
import com.lark.oapi.service.im.v1.model.P2MessageReceiveV1;
import com.lark.oapi.service.im.v1.model.ReplyMessageReq;
import com.lark.oapi.service.im.v1.model.ReplyMessageReqBody;
import com.lark.oapi.service.im.v1.model.ReplyMessageResp;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Transport abstraction wrapping the official Feishu/Lark Java SDK ({@code oapi-sdk})
 * WebSocket long-connection client and outbound IM message APIs.
 */
public interface FeishuStreamTransport {

    void start(String appId, String appSecret, Consumer<P2MessageReceiveV1> onMessage) throws Exception;

    void stop();

    boolean isConnected();

    String replyMessage(String messageId, String msgType, String contentJson) throws Exception;

    String createMessage(String receiveIdType, String receiveId, String msgType, String contentJson) throws Exception;

    /**
     * Default production transport backed by Feishu's official {@link com.lark.oapi.ws.Client}
     * and {@link com.lark.oapi.Client}.
     */
    final class SdkTransport implements FeishuStreamTransport {

        private static final Logger log = LoggerFactory.getLogger(SdkTransport.class);

        private final ReentrantLock lock = new ReentrantLock();
        private volatile Client apiClient;
        private volatile com.lark.oapi.ws.Client wsClient;
        private volatile boolean connected;

        @Override
        public void start(String appId, String appSecret, Consumer<P2MessageReceiveV1> onMessage) throws Exception {
            Objects.requireNonNull(onMessage, "onMessage must not be null");
            lock.lock();
            try {
                if (connected) {
                    return;
                }
                Client builtApi = Client.newBuilder(appId, appSecret).build();
                EventDispatcher dispatcher = EventDispatcher.newBuilder("", "")
                        .onP2MessageReceiveV1(new ImService.P2MessageReceiveV1Handler() {
                            @Override
                            public void handle(P2MessageReceiveV1 event) {
                                if (event != null) {
                                    onMessage.accept(event);
                                }
                            }
                        })
                        .build();
                com.lark.oapi.ws.Client builtWs = new com.lark.oapi.ws.Client.Builder(appId, appSecret)
                        .eventHandler(dispatcher)
                        .autoReconnect(true)
                        .build();
                builtWs.start();
                this.apiClient = builtApi;
                this.wsClient = builtWs;
                this.connected = true;
                log.info("Feishu WebSocket SDK client started");
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void stop() {
            com.lark.oapi.ws.Client currentWs;
            lock.lock();
            try {
                currentWs = this.wsClient;
                this.wsClient = null;
                this.apiClient = null;
                this.connected = false;
            } finally {
                lock.unlock();
            }
            if (currentWs != null) {
                shutdownWsClient(currentWs);
            }
        }

        @Override
        public boolean isConnected() {
            return connected;
        }

        @Override
        public String replyMessage(String messageId, String msgType, String contentJson) throws Exception {
            Client client = this.apiClient;
            if (client == null) {
                throw new IllegalStateException("Feishu API client is not initialized");
            }
            ReplyMessageReq req = ReplyMessageReq.newBuilder()
                    .messageId(messageId)
                    .replyMessageReqBody(ReplyMessageReqBody.newBuilder()
                            .msgType(msgType)
                            .content(contentJson)
                            .build())
                    .build();
            ReplyMessageResp resp = client.im().v1().message().reply(req);
            if (resp == null || !resp.success()) {
                int code = resp == null ? -1 : resp.getCode();
                String msg = resp == null ? "null response" : resp.getMsg();
                throw new IllegalStateException("Feishu replyMessage failed: code=" + code + ", msg=" + msg);
            }
            if (resp.getData() != null
                    && resp.getData().getMessageId() != null
                    && !resp.getData().getMessageId().isBlank()) {
                return resp.getData().getMessageId();
            }
            throw new IllegalStateException("Feishu replyMessage returned empty messageId");
        }

        @Override
        public String createMessage(String receiveIdType, String receiveId, String msgType, String contentJson)
                throws Exception {
            Client client = this.apiClient;
            if (client == null) {
                throw new IllegalStateException("Feishu API client is not initialized");
            }
            CreateMessageReq req = CreateMessageReq.newBuilder()
                    .receiveIdType(receiveIdType)
                    .createMessageReqBody(CreateMessageReqBody.newBuilder()
                            .receiveId(receiveId)
                            .msgType(msgType)
                            .content(contentJson)
                            .build())
                    .build();
            CreateMessageResp resp = client.im().v1().message().create(req);
            if (resp == null || !resp.success()) {
                int code = resp == null ? -1 : resp.getCode();
                String msg = resp == null ? "null response" : resp.getMsg();
                throw new IllegalStateException("Feishu createMessage failed: code=" + code + ", msg=" + msg);
            }
            if (resp.getData() != null
                    && resp.getData().getMessageId() != null
                    && !resp.getData().getMessageId().isBlank()) {
                return resp.getData().getMessageId();
            }
            throw new IllegalStateException("Feishu createMessage returned empty messageId");
        }

        private static void shutdownWsClient(com.lark.oapi.ws.Client ws) {
            try {
                Field autoReconnectField = com.lark.oapi.ws.Client.class.getDeclaredField("autoReconnect");
                autoReconnectField.setAccessible(true);
                autoReconnectField.set(ws, Boolean.FALSE);
            } catch (Exception ex) {
                log.debug("Unable to disable autoReconnect on Feishu ws.Client", ex);
            }
            try {
                Method disconnectMethod = com.lark.oapi.ws.Client.class.getDeclaredMethod("disconnect");
                disconnectMethod.setAccessible(true);
                disconnectMethod.invoke(ws);
            } catch (Exception ex) {
                log.warn("Error disconnecting Feishu WebSocket client", ex);
            }
            try {
                Field executorField = com.lark.oapi.ws.Client.class.getDeclaredField("executor");
                executorField.setAccessible(true);
                Object exec = executorField.get(ws);
                if (exec instanceof ExecutorService executorService) {
                    executorService.shutdownNow();
                }
            } catch (Exception ex) {
                log.debug("Unable to shutdown Feishu ws.Client executor", ex);
            }
        }
    }
}
