package com.waker.sandbox;

import java.time.Duration;

/**
 * Port for isolated command execution inside an ARM64-compatible container sandbox.
 */
public interface SandboxRunner {

    record ExecResult(int exitCode, String stdout, String stderr, boolean timedOut) {}

    ExecResult execute(String workspaceId, String command, Duration timeout);
}
