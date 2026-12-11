package com.waker.runtime.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class McpServerConfigTest {

    @Test
    void parsesTransportModesAndValidatesRequiredFields() {
        assertEquals(McpServerConfig.Transport.STDIO, McpServerConfig.Transport.fromString("stdio"));
        assertEquals(McpServerConfig.Transport.SSE, McpServerConfig.Transport.fromString("SSE"));
        assertEquals(
                McpServerConfig.Transport.STREAMABLE_HTTP, McpServerConfig.Transport.fromString("streamable-http"));
        assertEquals(
                McpServerConfig.Transport.STREAMABLE_HTTP, McpServerConfig.Transport.fromString("streamable_http"));

        assertThrows(WakerException.class, () -> McpServerConfig.Transport.fromString("grpc"));

        McpServerConfig missingCommand = McpServerConfig.builder()
                .name("local-fs")
                .transport(McpServerConfig.Transport.STDIO)
                .build();
        WakerException cmdEx = assertThrows(WakerException.class, missingCommand::validate);
        assertEquals(ErrorCode.INVALID_ARGUMENT, cmdEx.errorCode());

        McpServerConfig badUrl = McpServerConfig.builder()
                .name("remote")
                .transport(McpServerConfig.Transport.STREAMABLE_HTTP)
                .url("ftp://example.com/mcp")
                .build();
        assertThrows(WakerException.class, badUrl::validate);

        McpServerConfig zeroTimeout = McpServerConfig.builder()
                .name("local-fs")
                .transport(McpServerConfig.Transport.STDIO)
                .command("npx")
                .timeout(Duration.ZERO)
                .build();
        assertThrows(WakerException.class, zeroTimeout::validate);
    }

    @Test
    void enforcesEnvWhitelistAndResolvesPlaceholders() {
        Map<String, String> mockEnv = Map.of(
                "ALLOWED_TOKEN", "tok-123",
                "MCP_PORT", "8443",
                "SECRET_ADMIN_KEY", "should-not-leak");

        McpServerConfig valid = McpServerConfig.builder()
                .name("github")
                .transport(McpServerConfig.Transport.STREAMABLE_HTTP)
                .url("https://localhost:${MCP_PORT}/mcp")
                .allowedEnvVars(Set.of("ALLOWED_TOKEN", "MCP_PORT", "REGION"))
                .headers(Map.of(
                        "Authorization", "Bearer ${ALLOWED_TOKEN}",
                        "X-Region", "${REGION:us-east}"))
                .env(Map.of("ALLOWED_TOKEN", "${ALLOWED_TOKEN}"))
                .build();

        valid.validate();
        assertEquals("https://localhost:8443/mcp", valid.resolveUrl(mockEnv::get));
        assertEquals(
                Map.of("Authorization", "Bearer tok-123", "X-Region", "us-east"), valid.resolveHeaders(mockEnv::get));
        assertEquals(Map.of("ALLOWED_TOKEN", "tok-123", "MCP_PORT", "8443"), valid.resolveEnvironment(mockEnv::get));

        // Non-whitelisted env variable rejected
        McpServerConfig disallowedPlaceholder = valid.toBuilder()
                .headers(Map.of("X-Leak", "${SECRET_ADMIN_KEY}"))
                .build();
        WakerException forbidden =
                assertThrows(WakerException.class, () -> disallowedPlaceholder.resolveHeaders(mockEnv::get));
        assertEquals(ErrorCode.FORBIDDEN, forbidden.errorCode());

        // Non-whitelisted env key in stdio env map rejected
        McpServerConfig disallowedEnvKey = McpServerConfig.builder()
                .name("stdio-srv")
                .transport(McpServerConfig.Transport.STDIO)
                .command("echo")
                .allowedEnvVars(Set.of("SAFE_VAR"))
                .env(Map.of("OTHER_VAR", "val"))
                .build();
        WakerException envKeyEx = assertThrows(WakerException.class, disallowedEnvKey::validate);
        assertEquals(ErrorCode.FORBIDDEN, envKeyEx.errorCode());

        // Dangerous linker variables always blocked
        McpServerConfig dangerous = McpServerConfig.builder()
                .name("stdio-srv")
                .transport(McpServerConfig.Transport.STDIO)
                .command("echo")
                .env(Map.of("LD_PRELOAD", "/tmp/evil.so"))
                .build();
        assertEquals(
                ErrorCode.FORBIDDEN,
                assertThrows(WakerException.class, dangerous::validate).errorCode());

        // Unresolved required placeholder without default fails clearly
        McpServerConfig unresolved = McpServerConfig.builder()
                .name("sse-srv")
                .transport(McpServerConfig.Transport.SSE)
                .url("https://localhost:9000/sse")
                .headers(Map.of("X-Key", "${MISSING_KEY}"))
                .build();
        assertEquals(
                ErrorCode.INVALID_ARGUMENT,
                assertThrows(WakerException.class, () -> unresolved.resolveHeaders(mockEnv::get))
                        .errorCode());
    }

    @Test
    void filtersToolsByAllowAndDenyRules() {
        McpServerConfig allowAndDeny = McpServerConfig.builder()
                .name("db")
                .transport(McpServerConfig.Transport.STDIO)
                .command("mcp-db")
                .allowTools(List.of("query", "describe_table", "drop_table"))
                .denyTools(List.of("drop_table"))
                .build();

        assertTrue(allowAndDeny.isToolAllowed("query"));
        assertTrue(allowAndDeny.isToolAllowed("describe_table"));
        assertFalse(allowAndDeny.isToolAllowed("drop_table"), "denyTools must override allowTools");
        assertFalse(allowAndDeny.isToolAllowed("unlisted_tool"));

        McpServerConfig denyOnly = McpServerConfig.builder()
                .name("db")
                .transport(McpServerConfig.Transport.STDIO)
                .command("mcp-db")
                .denyTools(List.of("write_file"))
                .defaultToolsEnabled(true)
                .build();
        assertTrue(denyOnly.isToolAllowed("read_file"));
        assertFalse(denyOnly.isToolAllowed("write_file"));

        McpServerConfig disabledByDefault =
                denyOnly.toBuilder().defaultToolsEnabled(false).build();
        assertFalse(disabledByDefault.isToolAllowed("read_file"));
    }
}
