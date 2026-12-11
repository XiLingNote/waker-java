package com.waker.sandbox;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * Serializes sandbox acquisition and lifecycle operations per workspaceId using ReentrantLock
 * to avoid virtual-thread carrier pinning and prevent lock map memory leaks.
 */
public final class AcquireSerializer {

    private final KeyedLockRegistry registry = new KeyedLockRegistry();

    public <T> T executeSerialized(String workspaceId, Supplier<T> action) {
        Objects.requireNonNull(workspaceId, "workspaceId must not be null");
        Objects.requireNonNull(action, "action must not be null");
        return registry.withLock(workspaceId, action);
    }

    public void runSerialized(String workspaceId, Runnable action) {
        Objects.requireNonNull(action, "action must not be null");
        executeSerialized(workspaceId, () -> {
            action.run();
            return null;
        });
    }

    public int activeLockCount() {
        return registry.activeLockCount();
    }
}
