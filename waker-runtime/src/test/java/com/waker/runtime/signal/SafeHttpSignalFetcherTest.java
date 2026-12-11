package com.waker.runtime.signal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.sandbox.tools.UrlSafetyValidator;
import com.waker.storage.signal.SignalSourceRecord;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class SafeHttpSignalFetcherTest {

    @Test
    void blocksSsrfTargetsIncludingPrivateIpsMetadataAndRedirectToLoopback() throws Exception {
        SafeHttpSignalFetcher strictFetcher = new SafeHttpSignalFetcher(new UrlSafetyValidator());

        for (String dangerousUrl : List.of(
                "http://127.0.0.1:8080/feed.xml",
                "http://localhost:9000/rss",
                "http://169.254.169.254/latest/meta-data/",
                "http://10.0.0.5/internal",
                "http://192.168.1.10/status",
                "file:///etc/passwd")) {
            WakerException ex =
                    assertThrows(WakerException.class, () -> strictFetcher.fetch(source("rss", dangerousUrl, null)));
            assertEquals(ErrorCode.FORBIDDEN.code(), ex.code(), "Should forbid SSRF URL: " + dangerousUrl);
        }

        // Verify redirect hop re-validation blocks public-looking URL redirecting to 127.0.0.1
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/redirect-to-metadata", exchange -> {
            exchange.getResponseHeaders().add("Location", "http://169.254.169.254/latest/meta-data/");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.start();
        try {
            UrlSafetyValidator loopbackAllowedOnlyForHop0 = new UrlSafetyValidator(host -> {
                try {
                    if ("127.0.0.1".equals(host)) {
                        return new InetAddress[] {
                            InetAddress.getByAddress(host, new byte[] {93, (byte) 184, (byte) 216, 34})
                        };
                    }
                    return InetAddress.getAllByName(host);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            SafeHttpSignalFetcher redirectTestingFetcher = new SafeHttpSignalFetcher(
                    loopbackAllowedOnlyForHop0,
                    HttpClient.newBuilder()
                            .followRedirects(HttpClient.Redirect.NEVER)
                            .build(),
                    Duration.ofSeconds(5),
                    1024 * 1024,
                    5);

            WakerException redirectBlocked = assertThrows(
                    WakerException.class,
                    () -> redirectTestingFetcher.fetch(
                            source("rss", "http://127.0.0.1:" + port + "/redirect-to-metadata", null)));
            assertEquals(ErrorCode.FORBIDDEN.code(), redirectBlocked.code());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void parsesRss20AtomGitJsonAndWebDiffNormalizationWithHttpServer() throws Exception {
        String rssXml =
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <rss version="2.0">
                  <channel>
                    <title>Engineering Blog</title>
                    <item>
                      <title>Release v2.1.0</title>
                      <link>https://example.org/releases/2.1.0</link>
                      <description>&lt;p&gt;Fixes critical memory leak.&lt;/p&gt;</description>
                      <guid>rel-2.1.0</guid>
                      <pubDate>Fri, 11 Dec 2026 09:00:00 GMT</pubDate>
                    </item>
                  </channel>
                </rss>
                """;
        String atomXml =
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <feed xmlns="http://www.w3.org/2005/Atom">
                  <title>Repo Commits</title>
                  <entry>
                    <id>tag:github.com,2008:Grit::Commit/abc123</id>
                    <title>Fix virtual thread lock</title>
                    <link rel="alternate" href="https://github.com/org/repo/commit/abc123"/>
                    <updated>2026-12-11T10:15:00Z</updated>
                    <summary>Replaced synchronized with ReentrantLock</summary>
                  </entry>
                </feed>
                """;
        String gitCommitsJson =
                """
                [
                  {
                    "sha": "deadbeef1234",
                    "html_url": "https://github.com/org/repo/commit/deadbeef1234",
                    "commit": {
                      "message": "feat: add signal watcher\\n\\nDetailed notes",
                      "author": {"date": "2026-12-11T11:00:00Z"}
                    }
                  }
                ]
                """;

        final String[] webPageHolder = new String[] {
            "<html><head><script>var x=1;</script></head><body><h1>Pricing</h1><p>Starter:   $10/mo</p></body></html>"
        };

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/rss.xml", ex -> respond(ex, rssXml, "application/rss+xml"));
        server.createContext("/commits.atom", ex -> respond(ex, atomXml, "application/atom+xml"));
        server.createContext("/commits.json", ex -> respond(ex, gitCommitsJson, "application/json"));
        server.createContext("/page.html", ex -> respond(ex, webPageHolder[0], "text/html"));
        server.start();

        try {
            // Test-only validator allowing 127.0.0.1 for local HttpServer verification
            UrlSafetyValidator localTestValidator = new UrlSafetyValidator(host -> {
                try {
                    return new InetAddress[] {
                        InetAddress.getByAddress(host, new byte[] {93, (byte) 184, (byte) 216, 34})
                    };
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            SafeHttpSignalFetcher fetcher = new SafeHttpSignalFetcher(localTestValidator);

            // 1. RSS 2.0
            SignalFetchResult rssRes = fetcher.fetch(source("rss", "http://127.0.0.1:" + port + "/rss.xml", null));
            assertEquals(1, rssRes.items().size());
            assertEquals("Release v2.1.0", rssRes.items().get(0).title());
            assertEquals("Fixes critical memory leak.", rssRes.items().get(0).content());
            assertEquals(
                    "https://example.org/releases/2.1.0", rssRes.items().get(0).url());

            // 2. Git Atom
            SignalFetchResult atomRes =
                    fetcher.fetch(source("git", "http://127.0.0.1:" + port + "/commits.atom", null));
            assertEquals(1, atomRes.items().size());
            assertEquals("Fix virtual thread lock", atomRes.items().get(0).title());

            // 3. Git JSON
            SignalFetchResult gitJsonRes =
                    fetcher.fetch(source("git", "http://127.0.0.1:" + port + "/commits.json", null));
            assertEquals(1, gitJsonRes.items().size());
            assertEquals("feat: add signal watcher", gitJsonRes.items().get(0).title());
            assertEquals("deadbeef1234", gitJsonRes.items().get(0).externalId());

            // 4. Web Diff: first poll detects initial snapshot and returns fingerprint
            SignalFetchResult diff1 =
                    fetcher.fetch(source("web_diff", "http://127.0.0.1:" + port + "/page.html", null));
            assertEquals(1, diff1.items().size());
            assertNotNull(diff1.nextFingerprint());
            assertTrue(diff1.items().get(0).content().contains("Starter: $10/mo"));

            // Whitespace/tag-only jitter must yield 0 events!
            webPageHolder[0] =
                    "<html><body>  <!-- comment --> <h1>Pricing</h1>\n\n  <p>Starter: $10/mo</p> <style>.x{}</style></body></html>";
            SignalFetchResult diffJitter = fetcher.fetch(
                    source("web_diff", "http://127.0.0.1:" + port + "/page.html", diff1.nextFingerprint()));
            assertTrue(diffJitter.items().isEmpty(), "Whitespace/tag jitter must produce 0 events");
            assertEquals(diff1.nextFingerprint(), diffJitter.nextFingerprint());

            // Meaningful content change produces 1 new event and new fingerprint
            webPageHolder[0] = "<html><body><h1>Pricing</h1><p>Starter: $15/mo</p></body></html>";
            SignalFetchResult diffChanged = fetcher.fetch(
                    source("web_diff", "http://127.0.0.1:" + port + "/page.html", diffJitter.nextFingerprint()));
            assertEquals(1, diffChanged.items().size());
            assertTrue(diffChanged.items().get(0).content().contains("$15/mo"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsXxeInjectionInRssXml() {
        String xxePayload =
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE rss [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
                <rss version="2.0"><channel><item><title>&xxe;</title></item></channel></rss>
                """;
        assertThrows(WakerException.class, () -> SafeHttpSignalFetcher.parseRssOrAtom(xxePayload));
    }

    private static SignalSourceRecord source(String type, String url, String lastFingerprint) {
        Instant now = Instant.parse("2026-12-11T10:00:00Z");
        return new SignalSourceRecord(
                "src-test",
                "user-1",
                "proj-1",
                "ops-oncall",
                "Test Source",
                type,
                url,
                "{}",
                null,
                true,
                null,
                lastFingerprint,
                now,
                now);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, String body, String contentType)
            throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", contentType);
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
