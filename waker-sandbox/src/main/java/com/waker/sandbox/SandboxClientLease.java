package com.waker.sandbox;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * AutoCloseable lease wrapping a workspace-scoped sandbox and optional command cancellation scope.
 */
public final class SandboxClientLease implements AutoCloseable {

    private final Sandbox sandbox;
    private final CommandScope commandScope;
    private final AtomicBoolean released = new AtomicBoolean(false);

    public SandboxClientLease(Sandbox sandbox, CommandScope commandScope) {
        this.sandbox = Objects.requireNonNull(sandbox, "sandbox must not be null");
        this.commandScope = commandScope;
    }

    public Sandbox sandbox() {
        if (released.get()) {
            throw new IllegalStateException("Sandbox lease has already been closed");
        }
        sandbox.touch();
        return sandbox;
    }

    public CommandScope commandScope() {
        return commandScope;
    }

    @Override
    public void close() {
        if (released.compareAndSet(false, true)) {
            sandbox.touch();
        }
    }
}
