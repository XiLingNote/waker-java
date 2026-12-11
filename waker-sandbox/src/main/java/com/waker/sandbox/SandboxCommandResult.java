package com.waker.sandbox;

/**
 * Immutable result of a command execution inside a sandbox.
 */
public record SandboxCommandResult(
        int exitCode, String stdout, String stderr, boolean timedOut, boolean truncated, long durationMs) {

    public boolean isSuccess() {
        return !timedOut && exitCode == 0;
    }

    public SandboxRunner.ExecResult toExecResult() {
        return new SandboxRunner.ExecResult(exitCode, stdout, stderr, timedOut);
    }
}
