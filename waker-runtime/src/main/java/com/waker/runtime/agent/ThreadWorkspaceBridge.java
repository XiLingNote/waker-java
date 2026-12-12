package com.waker.runtime.agent;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

/**
 * Bridges per-thread workspace storage ({@code uploads/} and {@code outputs/}) with the thread-scoped sandbox
 * workspace directory so uploaded attachments are directly accessible under {@code uploads/} and generated outputs
 * appear in the thread's artifact drawer.
 */
public interface ThreadWorkspaceBridge {

    /**
     * Snapshot and optional prompt guidance returned prior to an agent invocation.
     */
    record PrepareResult(Optional<String> promptBlock, Map<String, String> preExistingOutputsSnapshot) {

        public PrepareResult {
            promptBlock = promptBlock == null ? Optional.empty() : promptBlock;
            preExistingOutputsSnapshot =
                    preExistingOutputsSnapshot == null ? Map.of() : Map.copyOf(preExistingOutputsSnapshot);
        }

        public static PrepareResult empty() {
            return new PrepareResult(Optional.empty(), Map.of());
        }
    }

    /**
     * Synchronizes thread uploads/artifacts into {@code sandboxWorkspace} before an invocation and produces optional
     * workspace guidance for the system prompt.
     */
    PrepareResult prepareBeforeCall(
            String threadId, String userId, String employeeId, Path sandboxWorkspace, boolean hasSandboxTools);

    /**
     * Synchronizes newly created or updated output artifacts from {@code sandboxWorkspace} back to thread artifact
     * storage after tool execution or invocation completion.
     *
     * @return number of artifact files copied/updated
     */
    int syncOutputsAfterCall(
            String threadId,
            String userId,
            String employeeId,
            Path sandboxWorkspace,
            Map<String, String> preExistingOutputsSnapshot);
}
