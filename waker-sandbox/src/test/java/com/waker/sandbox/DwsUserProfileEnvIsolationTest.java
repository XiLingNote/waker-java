package com.waker.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.sandbox.tools.BashTool;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DwsUserProfileEnvIsolationTest {

    @TempDir
    Path tempDir;

    @Test
    void shouldIsolateDwsConfigDirPerUserInsideBashTool() {
        Path profilesRoot = tempDir.resolve("dws-profiles");
        DwsUserProfileEnvProvider envProvider = new DwsUserProfileEnvProvider(profilesRoot);
        SandboxProperties props = SandboxProperties.builder()
                .mode("local")
                .workspaceRoot(tempDir.resolve("sandboxes").toString())
                .build();

        try (SandboxManager manager = new SandboxManager(props)) {
            BashTool bashTool = new BashTool(manager, "emp-assistant", envProvider);

            SandboxCommandResult aliceRes = SandboxExecutionContext.withUser(
                    "user-alice", () -> bashTool.run("printf '%s|%s|%s' \"$HOME\" \"$DWS_CONFIG_DIR\" \"$DWS_LANG\""));
            SandboxCommandResult bobRes = SandboxExecutionContext.withUser(
                    "user-bob", () -> bashTool.run("printf '%s|%s|%s' \"$HOME\" \"$DWS_CONFIG_DIR\" \"$DWS_LANG\""));
            SandboxCommandResult sysRes = SandboxExecutionContext.withUser(
                    "system", () -> bashTool.run("printf '%s' \"${DWS_CONFIG_DIR:-NONE}\""));

            assertEquals(0, aliceRes.exitCode());
            assertEquals(0, bobRes.exitCode());
            assertEquals(0, sysRes.exitCode());

            String aliceDir = profilesRoot
                    .resolve("user-alice")
                    .toAbsolutePath()
                    .normalize()
                    .toString();
            String bobDir = profilesRoot
                    .resolve("user-bob")
                    .toAbsolutePath()
                    .normalize()
                    .toString();

            assertEquals(aliceDir + "|" + aliceDir + "|zh", aliceRes.stdout());
            assertEquals(bobDir + "|" + bobDir + "|zh", bobRes.stdout());
            assertNotEquals(aliceDir, bobDir);
            assertTrue(Files.isDirectory(Path.of(aliceDir)));
            assertTrue(Files.isDirectory(Path.of(bobDir)));
            assertEquals("NONE", sysRes.stdout());
        }
    }

    @Test
    void shouldRejectTraversalAndSystemUsersForDwsProfileResolution() {
        DwsUserProfileEnvProvider envProvider = new DwsUserProfileEnvProvider(tempDir.resolve("dws-profiles"));

        WakerException traversal =
                assertThrows(WakerException.class, () -> envProvider.resolveUserConfigDir("../escape"));
        assertEquals(ErrorCode.PATH_TRAVERSAL_DENIED, traversal.errorCode());

        WakerException systemDenied =
                assertThrows(WakerException.class, () -> envProvider.resolveUserConfigDir("system"));
        assertEquals(ErrorCode.FORBIDDEN, systemDenied.errorCode());

        assertTrue(envProvider.resolveEnv("ws-1", null).isEmpty());
        assertTrue(envProvider.resolveEnv("ws-1", "anonymous").isEmpty());
    }

    @Test
    void shouldAppendOnlyTrustedAbsoluteExtraPathDirs() {
        Map<String, String> env = EnvPolicy.sanitize(
                Map.of(),
                Map.of("PATH", "/tmp/evil", "DWS_CONFIG_DIR", "/tmp/dws/alice"),
                List.of("/opt/dws/bin", "relative/dir", "/bad:path", "/tmp/../escape"));

        String path = env.get("PATH");
        assertTrue(path.startsWith(EnvPolicy.DEFAULT_SAFE_PATH));
        assertTrue(path.endsWith(":/opt/dws/bin"));
        assertFalse(path.contains("/tmp/evil"));
        assertFalse(path.contains("relative/dir"));
        assertFalse(path.contains("/bad:path"));
        assertFalse(path.contains(".."));
        assertEquals("/tmp/dws/alice", env.get("DWS_CONFIG_DIR"));
    }
}
