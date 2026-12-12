package com.waker.server.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.runtime.agent.ThreadWorkspaceBridge;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ThreadSandboxWorkspaceBridgeTest {

    @TempDir
    Path tempDir;

    @Test
    void syncsNewlyWrittenRootHtmlDeliverablesWithoutLeakingPreExistingOrIgnoredFiles() throws Exception {
        WorkspaceStorageProperties props = new WorkspaceStorageProperties(
                tempDir.resolve("workspace-data").toString(),
                10,
                1024L * 1024,
                5L * 1024 * 1024,
                16384,
                30,
                true,
                3,
                true,
                4000);
        WorkspaceFileStore fileStore = new WorkspaceFileStore(props);
        ThreadSandboxWorkspaceBridge bridge = new ThreadSandboxWorkspaceBridge(fileStore, null);

        Path employeeSandbox = tempDir.resolve("sandbox-emp-1");
        Files.createDirectories(employeeSandbox);
        Files.writeString(employeeSandbox.resolve("legacy.html"), "<h1>old</h1>", StandardCharsets.UTF_8);
        Files.writeString(employeeSandbox.resolve("AGENTS.md"), "# persona", StandardCharsets.UTF_8);
        Files.createDirectories(employeeSandbox.resolve(".hidden"));
        Files.writeString(employeeSandbox.resolve(".hidden/secret.html"), "<h1>secret</h1>", StandardCharsets.UTF_8);
        Files.createDirectories(employeeSandbox.resolve("node_modules/pkg"));
        Files.writeString(
                employeeSandbox.resolve("node_modules/pkg/index.html"), "<h1>dep</h1>", StandardCharsets.UTF_8);
        Files.createDirectories(employeeSandbox.resolve("threads/other-thread/outputs"));
        Files.writeString(
                employeeSandbox.resolve("threads/other-thread/outputs/other.html"),
                "<h1>other</h1>",
                StandardCharsets.UTF_8);

        String threadId = "thr-html-1";
        ThreadWorkspaceBridge.PrepareResult prepared =
                bridge.prepareBeforeCall(threadId, "u-1", "general-assistant", employeeSandbox, true);

        assertTrue(prepared.promptBlock().isPresent());
        String prompt = prepared.promptBlock().get();
        assertTrue(prompt.contains("Deliverable & HTML Artifact Rules:"));
        assertTrue(prompt.contains("threads/thr-html-1/outputs/index.html"));

        // Model writes index.html & nested asset directly in employee sandbox root instead of threads/<seg>/outputs/
        Files.writeString(
                employeeSandbox.resolve("index.html"),
                "<!doctype html><html><body><h1>Hello Root</h1></body></html>",
                StandardCharsets.UTF_8);
        Files.createDirectories(employeeSandbox.resolve("demo"));
        Files.writeString(employeeSandbox.resolve("demo/style.css"), "body { color: #111; }", StandardCharsets.UTF_8);

        int copied = bridge.syncOutputsAfterCall(
                threadId, "u-1", "general-assistant", employeeSandbox, prepared.preExistingOutputsSnapshot());
        assertEquals(2, copied);

        Path threadArtifactsDir = fileStore.threadArtifactsDir(threadId);
        assertTrue(Files.isRegularFile(threadArtifactsDir.resolve("index.html")));
        assertTrue(Files.isRegularFile(threadArtifactsDir.resolve("demo/style.css")));
        assertTrue(Files.readString(threadArtifactsDir.resolve("index.html")).contains("Hello Root"));

        // Pre-existing, ignored, hidden, and cross-thread files must NOT be synced
        assertFalse(Files.exists(threadArtifactsDir.resolve("legacy.html")));
        assertFalse(Files.exists(threadArtifactsDir.resolve("AGENTS.md")));
        assertFalse(Files.exists(threadArtifactsDir.resolve(".hidden/secret.html")));
        assertFalse(Files.exists(threadArtifactsDir.resolve("node_modules/pkg/index.html")));
        assertFalse(Files.exists(threadArtifactsDir.resolve("other.html")));
    }

    @Test
    void prefersExplicitThreadOutputsFileOverSameNameRootFallbackFile() throws Exception {
        WorkspaceStorageProperties props = new WorkspaceStorageProperties(
                tempDir.resolve("workspace-data-2").toString(),
                10,
                1024L * 1024,
                5L * 1024 * 1024,
                16384,
                30,
                true,
                3,
                true,
                4000);
        WorkspaceFileStore fileStore = new WorkspaceFileStore(props);
        ThreadSandboxWorkspaceBridge bridge = new ThreadSandboxWorkspaceBridge(fileStore, null);

        Path employeeSandbox = tempDir.resolve("sandbox-emp-2");
        Files.createDirectories(employeeSandbox);
        String threadId = "thr-html-2";
        ThreadWorkspaceBridge.PrepareResult prepared =
                bridge.prepareBeforeCall(threadId, "u-1", "general-assistant", employeeSandbox, true);

        Files.writeString(employeeSandbox.resolve("index.html"), "<h1>from-root</h1>", StandardCharsets.UTF_8);
        Path explicitOut = employeeSandbox.resolve("threads/thr-html-2/outputs/index.html");
        Files.createDirectories(explicitOut.getParent());
        Files.writeString(explicitOut, "<h1>from-thread-outputs</h1>", StandardCharsets.UTF_8);

        int copied = bridge.syncOutputsAfterCall(
                threadId, "u-1", "general-assistant", employeeSandbox, prepared.preExistingOutputsSnapshot());
        assertEquals(1, copied);
        assertEquals(
                "<h1>from-thread-outputs</h1>",
                Files.readString(fileStore.threadArtifactsDir(threadId).resolve("index.html")));
    }
}
