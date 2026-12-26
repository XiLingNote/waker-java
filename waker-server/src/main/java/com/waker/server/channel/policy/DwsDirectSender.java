package com.waker.server.channel.policy;

/**
 * Functional abstraction for proactive direct message delivery through personal DingTalk Workspace CLI ({@code dws}).
 */
@FunctionalInterface
public interface DwsDirectSender {

    /**
     * Sends a direct message via DWS on behalf of {@code userId} and returns a non-blank delivery receipt.
     *
     * @throws IllegalStateException when DWS is unavailable, delivery fails, or no valid receipt is returned
     */
    String sendDmWithReceipt(String userId, String recipient, String content);
}
