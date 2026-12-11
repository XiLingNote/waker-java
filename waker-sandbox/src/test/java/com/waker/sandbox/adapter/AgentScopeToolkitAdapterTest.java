package com.waker.sandbox.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.waker.common.json.JsonUtils;
import com.waker.sandbox.SandboxManager;
import com.waker.sandbox.SandboxProperties;
import com.waker.sandbox.tools.UrlSafetyValidator;
import com.waker.sandbox.tools.WebTools;
import com.waker.sandbox.tools.WorkspaceChangeTracker;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentScopeToolkitAdapterTest {

    @TempDir
    Path tempDir;

    @Test
    void shouldExposeOnlyAuthorizedToolsBasedOnCapabilities() {
        SandboxProperties props = SandboxProperties.builder()
                .mode("local")
                .workspaceRoot(tempDir.toString())
                .build();
        UrlSafetyValidator validator =
                new UrlSafetyValidator(host -> new InetAddress[] {InetAddress.getLoopbackAddress()});
        WebTools webToolsNoSearch = new WebTools(
                validator, (uri, t) -> new WebTools.FetchResponse(200, "text/plain", null, new byte[0]), null);
        WebTools webToolsWithSearch = new WebTools(
                validator,
                (uri, t) -> new WebTools.FetchResponse(200, "text/plain", null, new byte[0]),
                (q, max) -> List.of());

        try (SandboxManager manager = new SandboxManager(props)) {
            WakerSandboxToolkitFactory factory =
                    new WakerSandboxToolkitFactory(manager, webToolsNoSearch, new WorkspaceChangeTracker());

            Toolkit fsOnly = factory.createToolkit("emp-fs", SandboxToolCapabilities.of(true, false, false));
            assertEquals(
                    Set.of("read_file", "write_file", "edit_file", "list_dir", "grep_search"), fsOnly.getToolNames());
            assertTrue(fsOnly.getTool("read_file").isReadOnly());
            assertTrue(fsOnly.getTool("list_dir").isReadOnly());
            assertTrue(fsOnly.getTool("grep_search").isReadOnly());
            assertFalse(fsOnly.getTool("write_file").isReadOnly());
            assertFalse(fsOnly.getTool("edit_file").isReadOnly());

            Toolkit shellOnly = factory.createToolkit("emp-sh", SandboxToolCapabilities.of(false, true, false));
            assertEquals(Set.of("bash"), shellOnly.getToolNames());
            assertFalse(shellOnly.getTool("bash").isReadOnly());

            Toolkit webOnly = factory.createToolkit("emp-web", SandboxToolCapabilities.of(false, false, true));
            assertEquals(Set.of("web_fetch"), webOnly.getToolNames());
            assertTrue(webOnly.getTool("web_fetch").isReadOnly());

            // AllowedTools string mapping (mimicking DigitalEmployeeProfile.allowedTools)
            Toolkit profileTools = factory.createToolkit("emp-profile", List.of("filesystem", "web", "memory"));
            assertTrue(profileTools.getToolNames().contains("read_file"));
            assertTrue(profileTools.getToolNames().contains("web_fetch"));
            assertFalse(profileTools.getToolNames().contains("bash"));

            // With WebSearchBackend enabled
            WakerSandboxToolkitFactory searchFactory =
                    new WakerSandboxToolkitFactory(manager, webToolsWithSearch, new WorkspaceChangeTracker());
            Toolkit fullToolkit = searchFactory.createToolkit("emp-all", SandboxToolCapabilities.all());
            assertEquals(
                    Set.of(
                            "read_file",
                            "write_file",
                            "edit_file",
                            "list_dir",
                            "grep_search",
                            "bash",
                            "web_fetch",
                            "web_search"),
                    fullToolkit.getToolNames());
        }
    }

    @Test
    void shouldExecuteAllRegisteredToolsThroughAgentScopeToolkitCallTool() {
        SandboxProperties props = SandboxProperties.builder()
                .mode("local")
                .workspaceRoot(tempDir.toString())
                .build();

        UrlSafetyValidator validator = new UrlSafetyValidator(host -> {
            try {
                if ("public.example".equals(host)) {
                    return new InetAddress[] {InetAddress.getByName("93.184.216.34")};
                }
                return InetAddress.getAllByName(host);
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
        WebTools webTools = new WebTools(
                validator,
                (uri, timeout) -> new WebTools.FetchResponse(
                        200,
                        "text/html",
                        null,
                        "<html><body>Hello AgentScope Toolkit</body></html>".getBytes(StandardCharsets.UTF_8)),
                (q, max) -> List.of(new WebTools.WebSearchResult("Waker Docs", "https://public.example", "Snippet")));

        WorkspaceChangeTracker tracker = new WorkspaceChangeTracker();
        try (SandboxManager manager = new SandboxManager(props)) {
            WakerSandboxToolkitFactory factory = new WakerSandboxToolkitFactory(manager, webTools, tracker);
            Toolkit toolkit = factory.createToolkit("emp-calltool", SandboxToolCapabilities.all());

            // 1. write_file
            ToolResultBlock writeRes =
                    call(toolkit, "write_file", Map.of("path", "notes/hello.txt", "content", "alpha\nbeta\n"));
            assertNotNull(writeRes);
            assertFalse(isError(writeRes));
            assertTrue(extractText(writeRes).contains("notes/hello.txt"));

            // 2. read_file (with optional parameters omitted)
            ToolResultBlock readRes = call(toolkit, "read_file", Map.of("path", "notes/hello.txt"));
            assertFalse(isError(readRes));
            assertTrue(extractText(readRes).contains("1: alpha"));

            // 3. edit_file
            ToolResultBlock editRes = call(
                    toolkit, "edit_file", Map.of("path", "notes/hello.txt", "old_str", "beta", "new_str", "gamma"));
            assertFalse(isError(editRes));
            assertTrue(extractText(editRes).contains("Replaced 1 occurrence"));

            // 4. list_dir
            ToolResultBlock listRes = call(toolkit, "list_dir", Map.of("path", "notes"));
            assertFalse(isError(listRes));
            JsonNode listJson = JsonUtils.readTree(extractText(listRes));
            assertEquals("hello.txt", listJson.get(0).get("name").asText());

            // 5. grep_search
            ToolResultBlock grepRes = call(toolkit, "grep_search", Map.of("pattern", "gamma"));
            assertFalse(isError(grepRes));
            JsonNode grepJson = JsonUtils.readTree(extractText(grepRes));
            assertEquals(1, grepJson.size());
            assertEquals("notes/hello.txt", grepJson.get(0).get("path").asText());

            // 6. Path traversal via Toolkit returns error ToolResultBlock cleanly
            ToolResultBlock traversalRes = call(toolkit, "read_file", Map.of("path", "../../etc/passwd"));
            assertTrue(isError(traversalRes));

            // 7. bash
            ToolResultBlock bashRes = call(
                    toolkit,
                    "bash",
                    Map.of("command", "cat hello.txt", "working_directory", "notes", "timeout_seconds", 5));
            assertFalse(isError(bashRes));
            JsonNode bashJson = JsonUtils.readTree(extractText(bashRes));
            assertEquals(0, bashJson.get("exitCode").asInt());
            assertTrue(bashJson.get("stdout").asText().contains("gamma"));

            // 8. web_fetch (public success & SSRF error)
            ToolResultBlock fetchRes = call(toolkit, "web_fetch", Map.of("url", "https://public.example/page"));
            assertFalse(isError(fetchRes));
            JsonNode fetchJson = JsonUtils.readTree(extractText(fetchRes));
            assertEquals(200, fetchJson.get("statusCode").asInt());
            assertTrue(fetchJson.get("content").asText().contains("Hello AgentScope Toolkit"));

            ToolResultBlock ssrfRes =
                    call(toolkit, "web_fetch", Map.of("url", "http://169.254.169.254/latest/meta-data"));
            assertTrue(isError(ssrfRes));

            // 9. web_search
            ToolResultBlock searchRes = call(toolkit, "web_search", Map.of("query", "waker"));
            assertFalse(isError(searchRes));
            JsonNode searchJson = JsonUtils.readTree(extractText(searchRes));
            assertEquals("Waker Docs", searchJson.get(0).get("title").asText());
        }
    }

    private static ToolResultBlock call(Toolkit toolkit, String toolName, Map<String, Object> args) {
        ToolUseBlock useBlock = ToolUseBlock.builder()
                .id("call-" + toolName)
                .name(toolName)
                .input(args)
                .build();
        ToolCallParam param =
                ToolCallParam.builder().toolUseBlock(useBlock).input(args).build();
        return toolkit.callTool(param).block();
    }

    private static boolean isError(ToolResultBlock block) {
        return block.getState() == ToolResultState.ERROR;
    }

    private static String extractText(ToolResultBlock block) {
        StringBuilder sb = new StringBuilder();
        block.getOutput().forEach(content -> {
            if (content instanceof TextBlock tb) {
                sb.append(tb.getText());
            }
        });
        return sb.toString();
    }
}
