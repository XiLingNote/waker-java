package com.waker.sandbox;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tracks active sandbox command cancellations for a run so cancelling the run cascades to child processes.
 */
public final class CommandScope {

    private static final Logger log = LoggerFactory.getLogger(CommandScope.class);

    private final String runId;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final Set<Runnable> cancelHooks = ConcurrentHashMap.newKeySet();

    public CommandScope(String runId) {
        this.runId = (runId == null || runId.isBlank()) ? "unknown" : runId;
    }

    public String runId() {
        return runId;
    }

    public boolean isCancelled() {
        return cancelled.get();
    }

    public AutoCloseable registerCancelHook(Runnable hook) {
        if (hook == null) {
            return () -> {};
        }
        cancelHooks.add(hook);
        if (cancelled.get()) {
            cancelHooks.remove(hook);
            invokeSafely(hook);
            return () -> {};
        }
        return () -> cancelHooks.remove(hook);
    }

    public void cancelAll() {
        if (cancelled.compareAndSet(false, true)) {
            for (Runnable hook : cancelHooks) {
                invokeSafely(hook);
            }
            cancelHooks.clear();
        }
    }

    private void invokeSafely(Runnable hook) {
        try {
            hook.run();
        } catch (Exception ex) {
            log.warn("Failed to run sandbox cancel hook for runId={}: {}", runId, ex.getMessage());
        }
    }
}
