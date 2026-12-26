package com.waker.server.channel.core;

import com.waker.server.channel.bus.ChannelMessageBus;
import com.waker.server.channel.bus.OutboundMessage;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Coordinates lifecycle, hot reconfiguration, restart, and outbound dispatch for all registered IM adapters.
 */
public final class ChannelService implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ChannelService.class);

    private final ChannelMessageBus bus;
    private final Map<String, ChannelAdapter> adapters = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> activeConfigs = new ConcurrentHashMap<>();
    private final ReentrantLock lifecycleLock = new ReentrantLock();
    private volatile boolean serviceRunning;

    public ChannelService(ChannelMessageBus bus) {
        this.bus = Objects.requireNonNull(bus, "bus must not be null");
        this.bus.subscribeOutbound(this::dispatchOutbound);
        this.serviceRunning = true;
    }

    public void registerAdapter(ChannelAdapter adapter) {
        Objects.requireNonNull(adapter, "adapter must not be null");
        adapters.put(adapter.provider().toLowerCase(Locale.ROOT), adapter);
    }

    public Optional<ChannelAdapter> findAdapter(String provider) {
        if (provider == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(adapters.get(provider.trim().toLowerCase(Locale.ROOT)));
    }

    public boolean configureChannel(String provider, Map<String, Object> runtimeConfig) {
        String key = provider.trim().toLowerCase(Locale.ROOT);
        ChannelAdapter adapter = adapters.get(key);
        if (adapter == null) {
            return false;
        }
        lifecycleLock.lock();
        try {
            if (adapter.isRunning()) {
                adapter.stop();
            }
            Map<String, Object> copy = runtimeConfig == null ? Map.of() : Map.copyOf(runtimeConfig);
            activeConfigs.put(key, copy);
            adapter.start(copy);
            log.info("Configured and started IM channel provider={} running={}", key, adapter.isRunning());
            return adapter.isRunning();
        } catch (Exception ex) {
            log.error("Failed to configure IM channel provider={}", key, ex);
            return false;
        } finally {
            lifecycleLock.unlock();
        }
    }

    public boolean restartChannel(String provider) {
        String key = provider.trim().toLowerCase(Locale.ROOT);
        ChannelAdapter adapter = adapters.get(key);
        if (adapter == null) {
            return false;
        }
        lifecycleLock.lock();
        try {
            Map<String, Object> config = activeConfigs.get(key);
            if (config == null || config.isEmpty()) {
                return false;
            }
            if (adapter.isRunning()) {
                adapter.stop();
            }
            adapter.start(config);
            return adapter.isRunning();
        } catch (Exception ex) {
            log.error("Failed to restart IM channel provider={}", key, ex);
            return false;
        } finally {
            lifecycleLock.unlock();
        }
    }

    public boolean removeChannel(String provider) {
        String key = provider.trim().toLowerCase(Locale.ROOT);
        ChannelAdapter adapter = adapters.get(key);
        if (adapter == null) {
            return true;
        }
        lifecycleLock.lock();
        try {
            adapter.stop();
            activeConfigs.remove(key);
            log.info("Stopped and removed runtime config for IM channel provider={}", key);
            return !adapter.isRunning();
        } catch (Exception ex) {
            log.error("Failed to stop IM channel provider={}", key, ex);
            return false;
        } finally {
            lifecycleLock.unlock();
        }
    }

    public boolean isChannelRunning(String provider) {
        if (provider == null) {
            return false;
        }
        ChannelAdapter adapter = adapters.get(provider.trim().toLowerCase(Locale.ROOT));
        return adapter != null && adapter.isRunning();
    }

    public boolean hasAnyRunningAdapter() {
        for (ChannelAdapter adapter : adapters.values()) {
            if (adapter.isRunning()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Pauses all currently running adapters without deleting their cached runtime configs,
     * used when a replica steps down from cluster single-active IM leadership.
     */
    public void pauseAllAdapters() {
        lifecycleLock.lock();
        try {
            for (ChannelAdapter adapter : adapters.values()) {
                if (adapter.isRunning()) {
                    try {
                        adapter.stop();
                    } catch (Exception ex) {
                        log.warn("Error pausing channel adapter provider={}", adapter.provider(), ex);
                    }
                }
            }
        } finally {
            lifecycleLock.unlock();
        }
    }

    /**
     * Dispatches an outbound message directly to the matching adapter and returns its delivery receipt ID.
     */
    public String sendDirectWithReceipt(OutboundMessage message) {
        Objects.requireNonNull(message, "message must not be null");
        String key = message.channelType().trim().toLowerCase(Locale.ROOT);
        ChannelAdapter adapter = adapters.get(key);
        if (adapter == null) {
            throw new IllegalStateException("No adapter registered for outbound channel: " + message.channelType());
        }
        return adapter.sendWithReceipt(message);
    }

    public Map<String, Object> getStatus() {
        Map<String, Object> channels = new LinkedHashMap<>();
        for (Map.Entry<String, ChannelAdapter> entry : adapters.entrySet()) {
            channels.put(entry.getKey(), entry.getValue().statusSnapshot());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("service_running", serviceRunning);
        result.put("channels", channels);
        return result;
    }

    private void dispatchOutbound(OutboundMessage message) {
        if (message == null || message.channelType() == null) {
            return;
        }
        ChannelAdapter adapter = adapters.get(message.channelType().trim().toLowerCase(Locale.ROOT));
        if (adapter == null) {
            log.warn("No adapter registered for outbound channel={}", message.channelType());
            return;
        }
        adapter.send(message);
    }

    @Override
    public void close() {
        lifecycleLock.lock();
        try {
            serviceRunning = false;
            for (ChannelAdapter adapter : adapters.values()) {
                try {
                    adapter.stop();
                } catch (Exception ex) {
                    log.warn("Error stopping channel adapter provider={}", adapter.provider(), ex);
                }
            }
        } finally {
            lifecycleLock.unlock();
        }
    }
}
