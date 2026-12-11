package com.waker.server.project;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.llm.LlmMetricsRecorder;
import com.waker.runtime.llm.PriorityGuardedModel;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.server.polish.InputPolishService;
import com.waker.server.workspace.WorkspaceFileStore;
import com.waker.server.workspace.WorkspaceStorageProperties;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

class WorkspaceFileStoreSecurityTest {

    @TempDir
    Path tempDir;

    @Test
    void rejectsPathTraversalAbsolutePathsAndSymlinkEscapes() throws Exception {
        Path root = tempDir.resolve("ws-root");
        Files.createDirectories(root);
        Path outsideDir = tempDir.resolve("outside");
        Files.createDirectories(outsideDir);
        Path secretFile = outsideDir.resolve("secret.txt");
        Files.writeString(secretFile, "top-secret", StandardCharsets.UTF_8);

        WorkspaceStorageProperties props = new WorkspaceStorageProperties(
                root.toString(), 10, 1024 * 1024, 5 * 1024 * 1024, 16384, 30, true, 3, true, 4000);
        WorkspaceFileStore store = new WorkspaceFileStore(props);

        Path uploadsDir = store.threadUploadsDir("thread-1");
        store.ensureDirectory(uploadsDir);

        WakerException dotDot =
                assertThrows(WakerException.class, () -> store.resolveUnderDir(uploadsDir, "../../outside/secret.txt"));
        assertEquals(ErrorCode.PATH_TRAVERSAL_DENIED, dotDot.errorCode());

        WakerException absPath =
                assertThrows(WakerException.class, () -> store.resolveUnderDir(uploadsDir, "/etc/passwd"));
        assertEquals(ErrorCode.PATH_TRAVERSAL_DENIED, absPath.errorCode());

        WakerException nulPath =
                assertThrows(WakerException.class, () -> store.resolveUnderDir(uploadsDir, "note\0.txt"));
        assertEquals(ErrorCode.PATH_TRAVERSAL_DENIED, nulPath.errorCode());

        WakerException drivePath =
                assertThrows(WakerException.class, () -> store.resolveUnderDir(uploadsDir, "C:\\temp\\a.txt"));
        assertEquals(ErrorCode.PATH_TRAVERSAL_DENIED, drivePath.errorCode());

        Path symlink = uploadsDir.resolve("escape-link.txt");
        Files.createSymbolicLink(symlink, secretFile);
        WakerException symlinkEx =
                assertThrows(WakerException.class, () -> store.resolveUnderDir(uploadsDir, "escape-link.txt"));
        assertEquals(ErrorCode.PATH_TRAVERSAL_DENIED, symlinkEx.errorCode());

        Path linkDir = uploadsDir.resolve("linked-dir");
        Files.createSymbolicLink(linkDir, outsideDir);
        WakerException dirSymlinkEx =
                assertThrows(WakerException.class, () -> store.resolveUnderDir(uploadsDir, "linked-dir/secret.txt"));
        assertEquals(ErrorCode.PATH_TRAVERSAL_DENIED, dirSymlinkEx.errorCode());
    }

    @Test
    void inputPolishUsesWakerLlmModelFactoryAndFallsBackDeterministicallyOnError() {
        WorkspaceStorageProperties wsProps = WorkspaceStorageProperties.defaults();
        WakerRuntimeProperties rtProps = WakerRuntimeProperties.defaults();
        PriorityLlmLimiter limiter = new PriorityLlmLimiter(2);

        WakerLlmModelFactory workingFactory = modelName -> new PriorityGuardedModel(
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(List.of(TextBlock.builder()
                                                .text("Please summarize ")
                                                .build()))
                                        .build(),
                                ChatResponse.builder()
                                        .content(List.of(TextBlock.builder()
                                                .text("the Q4 roadmap clearly.")
                                                .build()))
                                        .finishReason("stop")
                                        .build());
                    }

                    @Override
                    public String getModelName() {
                        return "mock-polish-model";
                    }
                },
                limiter,
                2000L,
                true,
                LlmMetricsRecorder.noop(limiter));

        InputPolishService service = new InputPolishService(wsProps, rtProps, workingFactory);
        InputPolishService.PolishResult res = service.polish("summarize q4 roadmap pls", null, "en", null);
        assertTrue(res.changed());
        assertFalse(res.fallback());
        assertEquals("Please summarize the Q4 roadmap clearly.", res.polished());

        // Blank text throws 400 INVALID_ARGUMENT
        WakerException blankEx = assertThrows(WakerException.class, () -> service.polish("   ", null, null, null));
        assertEquals(ErrorCode.INVALID_ARGUMENT, blankEx.errorCode());

        // Failing model falls back cleanly without failing request
        WakerLlmModelFactory failingFactory = modelName -> new PriorityGuardedModel(
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.error(new IllegalStateException("LLM gateway offline"));
                    }

                    @Override
                    public String getModelName() {
                        return "broken-model";
                    }
                },
                limiter,
                2000L,
                true,
                LlmMetricsRecorder.noop(limiter));

        InputPolishService fallbackService = new InputPolishService(wsProps, rtProps, failingFactory);
        InputPolishService.PolishResult fallbackRes =
                fallbackService.polish("draft   prompt   with extra spaces", null, null, null);
        assertTrue(fallbackRes.fallback());
        assertTrue(fallbackRes.changed());
        assertEquals("Draft prompt with extra spaces", fallbackRes.polished());
    }
}
