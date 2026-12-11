package com.waker.sandbox.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.sandbox.SandboxClientLease;
import com.waker.sandbox.SandboxCommandResult;
import com.waker.sandbox.SandboxManager;
import com.waker.sandbox.SandboxProperties;
import com.waker.sandbox.SandboxRunner;
import com.waker.sandbox.Utf8ByteTruncator;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BuiltInToolsAndSecurityTest {

    @TempDir
    Path tempDir;

    @Test
    void shouldPerformFileOperationsEnforceSizeLimitAndBlockPathTraversalAndSymlinkEscape() throws Exception {
        SandboxProperties props = SandboxProperties.builder()
                .mode("local")
                .maxFileBytes(128)
                .maxOutputBytes(4096)
                .workspaceRoot(tempDir.resolve("sandboxes").toString())
                .build();

        Path outsideDir = tempDir.resolve("outside");
        Files.createDirectories(outsideDir);
        Path outsideSecret = outsideDir.resolve("secret.txt");
        Files.writeString(outsideSecret, "TOP_SECRET", StandardCharsets.UTF_8);

        try (SandboxManager manager = new SandboxManager(props);
                SandboxClientLease lease = manager.acquire("ws-files")) {
            WorkspaceChangeTracker tracker = new WorkspaceChangeTracker();
            BuiltInFileTools files = new BuiltInFileTools(manager, "ws-files", tracker);

            files.writeFile("src/App.java", "line1\nhello world\nhello world\n");
            files.writeFile("README.md", "# Demo\nhello waker\n");

            List<BuiltInFileTools.DirectoryEntry> rootEntries = files.listDir(".");
            assertEquals(2, rootEntries.size());
            assertEquals("README.md", rootEntries.get(0).name());
            assertEquals("src", rootEntries.get(1).name());
            assertTrue(rootEntries.get(1).directory());

            String content = files.readFile("src/App.java", 1, 2);
            assertTrue(content.contains("1: line1"));
            assertTrue(content.contains("2: hello world"));
            assertFalse(content.contains("3: hello world"));

            WakerException conflict =
                    assertThrows(WakerException.class, () -> files.editFile("src/App.java", "hello", "hi", false));
            assertEquals(ErrorCode.CONFLICT, conflict.errorCode());

            String replaced = files.editFile("src/App.java", "hello", "hi", true);
            assertTrue(replaced.contains("2 occurrence"));
            assertTrue(files.readFile("src/App.java", 1, 10).contains("hi world"));

            List<BuiltInFileTools.GrepMatch> matches = files.grepSearch("waker", ".", 10);
            assertEquals(1, matches.size());
            assertEquals("README.md", matches.get(0).path());
            assertEquals(2, matches.get(0).lineNumber());

            assertEquals(3, tracker.snapshot("ws-files").size());
            assertEquals(
                    WorkspaceChangeTracker.ChangeType.CREATED,
                    tracker.snapshot("ws-files").get(0).type());
            assertEquals(
                    WorkspaceChangeTracker.ChangeType.MODIFIED,
                    tracker.snapshot("ws-files").get(2).type());

            // File size limit enforcement
            String oversized = "X".repeat(200);
            WakerException writeLimitEx =
                    assertThrows(WakerException.class, () -> files.writeFile("big.txt", oversized));
            assertEquals(ErrorCode.INVALID_ARGUMENT, writeLimitEx.errorCode());

            Path externalBig = lease.sandbox().workspaceDir().resolve("external-big.txt");
            Files.writeString(externalBig, oversized, StandardCharsets.UTF_8);
            WakerException readLimitEx =
                    assertThrows(WakerException.class, () -> files.readFile("external-big.txt", 1, 10));
            assertEquals(ErrorCode.INVALID_ARGUMENT, readLimitEx.errorCode());

            // Path traversal and absolute path interception
            for (String badPath : List.of(
                    "../outside/secret.txt",
                    "src/../../outside/secret.txt",
                    "..\\outside\\secret.txt",
                    "/etc/passwd",
                    "C:\\Windows\\win.ini",
                    "bad\0name.txt",
                    "   ")) {
                WakerException ex = assertThrows(
                        WakerException.class, () -> files.readFile(badPath, 1, 10), "Expected denial for: " + badPath);
                assertEquals(ErrorCode.PATH_TRAVERSAL_DENIED, ex.errorCode());
            }

            // Symlink escape interception: direct file symlink, directory symlink, and dangling symlink
            Path wsDir = lease.sandbox().workspaceDir();
            Files.createSymbolicLink(wsDir.resolve("escape-file.txt"), outsideSecret);
            Files.createSymbolicLink(wsDir.resolve("escape-dir"), outsideDir);
            Files.createSymbolicLink(wsDir.resolve("dangling-escape.txt"), outsideDir.resolve("nonexistent.txt"));

            assertEquals(
                    ErrorCode.PATH_TRAVERSAL_DENIED,
                    assertThrows(WakerException.class, () -> files.readFile("escape-file.txt", 1, 10))
                            .errorCode());
            assertEquals(
                    ErrorCode.PATH_TRAVERSAL_DENIED,
                    assertThrows(WakerException.class, () -> files.writeFile("escape-dir/pwn.txt", "x"))
                            .errorCode());
            assertEquals(
                    ErrorCode.PATH_TRAVERSAL_DENIED,
                    assertThrows(WakerException.class, () -> files.writeFile("dangling-escape.txt", "x"))
                            .errorCode());

            // listDir & grepSearch ignore escaping symlinks without leaking outside data
            List<BuiltInFileTools.DirectoryEntry> filteredListing = files.listDir(".");
            assertFalse(filteredListing.stream().anyMatch(e -> e.name().startsWith("escape-")));
            assertTrue(files.grepSearch("TOP_SECRET", ".", 10).isEmpty());

            // Workspace isolation check: ws-other cannot see files written in ws-files
            BuiltInFileTools otherFiles = new BuiltInFileTools(manager, "ws-other", tracker);
            assertTrue(otherFiles.listDir(".").isEmpty());
            assertEquals(
                    ErrorCode.NOT_FOUND,
                    assertThrows(WakerException.class, () -> otherFiles.readFile("README.md", 1, 10))
                            .errorCode());
        }
    }

    @Test
    void shouldValidateBashToolWorkingDirTimeoutAndTruncateUtf8Output() throws Exception {
        SandboxProperties props = SandboxProperties.builder()
                .mode("local")
                .maxOutputBytes(15)
                .defaultTimeoutSeconds(5)
                .maxTimeoutSeconds(10)
                .workspaceRoot(tempDir.resolve("bash-sandboxes").toString())
                .build();

        try (SandboxManager manager = new SandboxManager(props)) {
            BuiltInFileTools files = new BuiltInFileTools(manager, "ws-bash", new WorkspaceChangeTracker());
            files.writeFile("subdir/hello.txt", "world");

            BashTool bash = new BashTool(manager, "ws-bash");
            SandboxCommandResult ok = bash.run("cat hello.txt", "subdir", 3, null);
            assertTrue(ok.isSuccess());
            assertEquals("world", ok.stdout().trim());

            // Working directory traversal and command injection attempts must be blocked
            assertEquals(
                    ErrorCode.PATH_TRAVERSAL_DENIED,
                    assertThrows(WakerException.class, () -> bash.run("pwd", "../outside", 2, null))
                            .errorCode());
            assertEquals(
                    ErrorCode.PATH_TRAVERSAL_DENIED,
                    assertThrows(WakerException.class, () -> bash.run("pwd", "/etc", 2, null))
                            .errorCode());
            assertEquals(
                    ErrorCode.INVALID_ARGUMENT,
                    assertThrows(WakerException.class, () -> bash.run("pwd", "subdir;id", 2, null))
                            .errorCode());
            assertEquals(
                    ErrorCode.INVALID_ARGUMENT,
                    assertThrows(WakerException.class, () -> bash.run("   ", ".", 2, null))
                            .errorCode());
            assertEquals(
                    ErrorCode.INVALID_ARGUMENT,
                    assertThrows(WakerException.class, () -> bash.run("pwd", ".", 0, null))
                            .errorCode());
        }

        // Verify BashTool delegates through SandboxRunner and applies UTF-8 truncation fallback
        SandboxRunner customRunner =
                (workspaceId, command, timeout) -> new SandboxRunner.ExecResult(0, "你好世界测试超长输出", "", false);
        BashTool runnerBash = new BashTool(customRunner, "ws-custom", props);
        SandboxCommandResult truncated = runnerBash.run("echo test");
        assertTrue(truncated.truncated());
        assertFalse(truncated.stdout().contains("\uFFFD"));
        assertTrue(truncated.stdout().endsWith(Utf8ByteTruncator.TRUNCATION_NOTICE));
    }

    @Test
    void shouldBlockAllSsrfRangesObfuscatedIpsAndRedirectTargets() throws Exception {
        UrlSafetyValidator validator = new UrlSafetyValidator(host -> {
            try {
                return switch (host) {
                    case "public.example", "hop2.example" -> new InetAddress[] {InetAddress.getByName("93.184.216.34")};
                    case "private-a.internal-test" -> new InetAddress[] {InetAddress.getByName("10.0.0.12")};
                    case "private-b.internal-test" -> new InetAddress[] {InetAddress.getByName("172.16.5.4")};
                    case "private-c.internal-test" -> new InetAddress[] {InetAddress.getByName("192.168.1.100")};
                    case "cgnat.internal-test" -> new InetAddress[] {InetAddress.getByName("100.64.0.8")};
                    case "meta.internal-test" -> new InetAddress[] {InetAddress.getByName("169.254.169.254")};
                    case "ipv6ula.internal-test" -> new InetAddress[] {InetAddress.getByName("fc00::1")};
                    case "ipv6ll.internal-test" -> new InetAddress[] {InetAddress.getByName("fe80::1")};
                    case "mixed.rebind-test" -> new InetAddress[] {
                        InetAddress.getByName("93.184.216.34"), InetAddress.getByName("192.168.0.1")
                    };
                    default -> InetAddress.getAllByName(host);
                };
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });

        assertEquals(
                "https://public.example/docs",
                validator.validatePublicHttpUrl("https://public.example/docs").toString());

        List<String> blockedUrls = List.of(
                "file:///etc/passwd",
                "ftp://public.example/file",
                "gopher://public.example:70/_",
                "javascript:alert(1)",
                "http://public.example@127.0.0.1/secret",
                "http://localhost:8080/health",
                "http://localhost.localdomain/api",
                "http://metadata.google.internal/computeMetadata/v1/",
                "http://service.local/admin",
                "http://127.0.0.1:8080/",
                "http://127.255.255.254/",
                "http://10.0.0.1/",
                "http://172.16.0.1/",
                "http://172.31.255.254/",
                "http://192.168.1.1/",
                "http://169.254.169.254/latest/meta-data",
                "http://100.64.0.1/",
                "http://0.0.0.0/",
                "http://224.0.0.1/",
                "http://[::1]:8080/",
                "http://[::]/",
                "http://[fe80::1]/",
                "http://[fc00::1]/",
                "http://[fd12:3456:789a::1]/",
                "http://[::ffff:127.0.0.1]/",
                "http://[::ffff:10.0.0.1]/",
                "http://[64:ff9b::127.0.0.1]/",
                "http://2130706433/",
                "http://0x7f000001/",
                "http://0177.0.0.1/",
                "http://127.1/",
                "http://private-a.internal-test/",
                "http://private-b.internal-test/",
                "http://private-c.internal-test/",
                "http://cgnat.internal-test/",
                "http://meta.internal-test/",
                "http://ipv6ula.internal-test/",
                "http://ipv6ll.internal-test/",
                "http://mixed.rebind-test/");

        for (String url : blockedUrls) {
            WakerException ex = assertThrows(
                    WakerException.class, () -> validator.validatePublicHttpUrl(url), "Should block URL: " + url);
            assertEquals(ErrorCode.FORBIDDEN, ex.errorCode(), "Expected FORBIDDEN for URL: " + url);
        }

        // Redirect SSRF validation: 302 -> 169.254.169.254 must stop BEFORE second HTTP call
        AtomicInteger fetchCalls = new AtomicInteger(0);
        WebTools redirectTrapTools = new WebTools(
                validator,
                (uri, timeout) -> {
                    fetchCalls.incrementAndGet();
                    return new WebTools.FetchResponse(
                            302, "text/plain", "http://169.254.169.254/latest/meta-data", new byte[0]);
                },
                null);
        WakerException redirectBlocked =
                assertThrows(WakerException.class, () -> redirectTrapTools.webFetch("https://public.example/start"));
        assertEquals(ErrorCode.FORBIDDEN, redirectBlocked.errorCode());
        assertEquals(1, fetchCalls.get());

        // Safe public redirect followed by UTF-8 truncation & HTML stripping
        WebTools safeRedirectTools = new WebTools(
                validator,
                (uri, timeout) -> {
                    if ("/start".equals(uri.getPath())) {
                        return new WebTools.FetchResponse(302, "text/plain", "https://hop2.example/page", new byte[0]);
                    }
                    return new WebTools.FetchResponse(
                            200,
                            "text/html; charset=utf-8",
                            null,
                            "<html><body><h1>你好世界</h1><p>超长内容截断验证</p></body></html>".getBytes(StandardCharsets.UTF_8));
                },
                (q, max) -> List.of(new WebTools.WebSearchResult("Waker", "https://public.example", "Query: " + q)),
                40,
                3);
        WebTools.WebFetchResult fetched = safeRedirectTools.webFetch("https://public.example/start");
        assertEquals("https://hop2.example/page", fetched.url());
        assertEquals(200, fetched.statusCode());
        assertTrue(fetched.truncated());
        assertFalse(fetched.content().contains("<h1>"));
        assertFalse(fetched.content().contains("\uFFFD"));
        assertTrue(fetched.content().endsWith(Utf8ByteTruncator.TRUNCATION_NOTICE));

        // End-to-end HttpClient injection test against local HttpServer
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ok", exchange -> {
            byte[] payload = "Hello Waker HTTP Client 测试中文内容".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain; charset=utf-8");
            exchange.sendResponseHeaders(200, payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        server.createContext("/redirect-ssrf", exchange -> {
            exchange.getResponseHeaders().add("Location", "http://169.254.169.254/latest/meta-data");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            // Override DNS ONLY for 127.0.0.1 to reach the local test HttpServer while keeping 169.254.169.254 blocked
            UrlSafetyValidator testHttpClientValidator = new UrlSafetyValidator(host -> {
                try {
                    if ("127.0.0.1".equals(host)) {
                        return new InetAddress[] {
                            InetAddress.getByAddress("test.public", new byte[] {93, (byte) 184, (byte) 216, 34})
                        };
                    }
                    return InetAddress.getAllByName(host);
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });
            HttpClient customClient = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(3))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
            WebTools httpClientWebTools = new WebTools(testHttpClientValidator, customClient, null);
            WebTools.WebFetchResult clientResult = httpClientWebTools.webFetch("http://127.0.0.1:" + port + "/ok");
            assertEquals(200, clientResult.statusCode());
            assertTrue(clientResult.content().contains("Hello Waker HTTP Client 测试中文内容"));

            WakerException httpClientRedirectBlocked = assertThrows(
                    WakerException.class,
                    () -> httpClientWebTools.webFetch("http://127.0.0.1:" + port + "/redirect-ssrf"));
            assertEquals(ErrorCode.FORBIDDEN, httpClientRedirectBlocked.errorCode());
        } finally {
            server.stop(0);
        }
    }
}
