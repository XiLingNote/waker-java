package com.waker.server.channel.core;

import com.waker.server.channel.bus.OutboundMessage;
import java.util.Map;

/**
 * Common lifecycle and transport contract for all IM channel adapters (DingTalk, WeChat, etc.).
 */
public interface ChannelAdapter {

    String provider();

    void start(Map<String, Object> runtimeConfig);

    void stop();

    boolean isRunning();

    void send(OutboundMessage message);

    /**
     * Dispatches an outbound message and returns an adapter-assigned message/receipt ID when available.
     */
    default String sendWithReceipt(OutboundMessage message) {
        send(message);
        return "";
    }

    Map<String, Object> statusSnapshot();
}
