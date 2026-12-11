package com.waker.server.channel.bus;

import com.waker.common.trace.TraceContext;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Thread-safe pub/sub bus connecting IM channel adapters and the Waker channel run policy.
 */
public final class ChannelMessageBus implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ChannelMessageBus.class);

    private final List<Consumer<InboundMessage>> inboundSubscribers = new CopyOnWriteArrayList<>();
    private final List<Consumer<OutboundMessage>> outboundSubscribers = new CopyOnWriteArrayList<>();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public void subscribeInbound(Consumer<InboundMessage> consumer) {
        inboundSubscribers.add(Objects.requireNonNull(consumer, "consumer must not be null"));
    }

    public void unsubscribeInbound(Consumer<InboundMessage> consumer) {
        inboundSubscribers.remove(consumer);
    }

    public void subscribeOutbound(Consumer<OutboundMessage> consumer) {
        outboundSubscribers.add(Objects.requireNonNull(consumer, "consumer must not be null"));
    }

    public void unsubscribeOutbound(Consumer<OutboundMessage> consumer) {
        outboundSubscribers.remove(consumer);
    }

    public void publishInbound(InboundMessage message) {
        Objects.requireNonNull(message, "message must not be null");
        TraceContext current = TraceContext.current();
        TraceContext trace =
                (current.traceId() == null || current.traceId().isBlank()) ? TraceContext.newTrace(null) : current;
        for (Consumer<InboundMessage> subscriber : inboundSubscribers) {
            try (TraceContext.Scope ignored = trace.openScope()) {
                subscriber.accept(message);
            } catch (Exception ex) {
                log.error(
                        "Inbound subscriber failed for channel={} messageId={}",
                        message.channelType(),
                        message.messageId(),
                        ex);
            }
        }
    }

    public void publishInboundAsync(InboundMessage message) {
        Objects.requireNonNull(message, "message must not be null");
        TraceContext current = TraceContext.current();
        TraceContext trace =
                (current.traceId() == null || current.traceId().isBlank()) ? TraceContext.newTrace(null) : current;
        executor.submit(trace.wrap(() -> publishInbound(message)));
    }

    public void publishOutbound(OutboundMessage message) {
        Objects.requireNonNull(message, "message must not be null");
        for (Consumer<OutboundMessage> subscriber : outboundSubscribers) {
            try {
                subscriber.accept(message);
            } catch (Exception ex) {
                log.error(
                        "Outbound subscriber failed for channel={} chatId={}",
                        message.channelType(),
                        message.externalChatId(),
                        ex);
            }
        }
    }

    @Override
    public void close() {
        executor.close();
    }
}
