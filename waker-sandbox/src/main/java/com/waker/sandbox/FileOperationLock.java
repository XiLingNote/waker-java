package com.waker.sandbox;

import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Per-file ReentrantLock preventing concurrent read/write races without pinning virtual threads
 * and releasing idle lock entries once all holders exit.
 */
public final class FileOperationLock {

    private final KeyedLockRegistry registry = new KeyedLockRegistry();

    public <T> T withLock(Path path, Supplier<T> operation) {
        Objects.requireNonNull(path, "path must not be null");
        Objects.requireNonNull(operation, "operation must not be null");
        String canonicalKey = path.toAbsolutePath().normalize().toString();
        return registry.withLock(canonicalKey, operation);
    }

    public void runWithLock(Path path, Runnable operation) {
        Objects.requireNonNull(operation, "operation must not be null");
        withLock(path, () -> {
            operation.run();
            return null;
        });
    }

    public int activeLockCount() {
        return registry.activeLockCount();
    }
}
