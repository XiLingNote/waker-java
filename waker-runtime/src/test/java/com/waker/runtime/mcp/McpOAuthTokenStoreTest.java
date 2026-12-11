package com.waker.runtime.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class McpOAuthTokenStoreTest {

    @Test
    void cachesAndRefreshesTokensOnExpiryWithPerKeySingleFlightLock() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        McpOAuthTokenStore store = new McpOAuthTokenStore(clock);

        McpServerConfig config = McpServerConfig.builder()
                .name("oauth-srv")
                .transport(McpServerConfig.Transport.STREAMABLE_HTTP)
                .url("https://mcp.example.com")
                .oauth(new McpServerConfig.OAuthConfig(
                        true, "https://auth.example.com/token", "cid", "csec", "read", Duration.ofSeconds(30)))
                .build();

        AtomicInteger refreshCalls = new AtomicInteger();
        McpOAuthTokenStore.TokenRefreshProvider refresher = (owner, cfg, prev) -> {
            int seq = refreshCalls.incrementAndGet();
            try {
                Thread.sleep(30L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return new McpOAuthTokenStore.OAuthToken(
                    "access-" + seq, "refresh-" + seq, "Bearer", clock.instant().plusSeconds(120));
        };

        // 24 concurrent virtual threads request the same missing/expiring token simultaneously
        int threads = 24;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<McpOAuthTokenStore.OAuthToken>> futures = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < threads; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    return store.getOrRefresh("emp-1", config, refresher);
                }));
            }
            ready.await();
            start.countDown();
            for (Future<McpOAuthTokenStore.OAuthToken> future : futures) {
                assertEquals("access-1", future.get().accessToken());
            }
        }
        assertEquals(1, refreshCalls.get(), "Single-flight ReentrantLock must prevent refresh stampede");

        // Still valid before refresh skew window (t + 80s, expires at 120s, skew 30s -> valid until 90s)
        clock.advance(Duration.ofSeconds(80));
        assertEquals("access-1", store.getOrRefresh("emp-1", config, refresher).accessToken());
        assertEquals(1, refreshCalls.get());

        // Enter refresh skew window (t + 95s -> remaining 25s < 30s skew) -> triggers refresh
        clock.advance(Duration.ofSeconds(15));
        assertEquals("access-2", store.getOrRefresh("emp-1", config, refresher).accessToken());
        assertEquals(2, refreshCalls.get());

        // Different owner key gets independent cache & refresh
        assertEquals("access-3", store.getOrRefresh("emp-2", config, refresher).accessToken());
        assertEquals(3, refreshCalls.get());
    }

    @Test
    void refreshesViaHttpTokenEndpointWithoutHardcodedSecrets() throws IOException {
        AtomicInteger callCount = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/oauth/token", exchange -> {
            int seq = callCount.incrementAndGet();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String payload;
            if (seq == 1) {
                assertTrue(body.contains("grant_type=client_credentials"));
                assertTrue(body.contains("client_id=test-client"));
                assertTrue(body.contains("client_secret=env-secret-value"));
                payload = "{\"access_token\":\"http-tok-1\",\"refresh_token\":\"rt-1\",\"expires_in\":300}";
            } else {
                assertTrue(body.contains("grant_type=refresh_token"));
                assertTrue(body.contains("refresh_token=rt-1"));
                payload = "{\"access_token\":\"http-tok-2\",\"refresh_token\":\"rt-2\",\"expires_in\":300}";
            }
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
            Map<String, String> env = Map.of("TEST_OAUTH_SECRET", "env-secret-value");
            McpOAuthTokenStore.HttpOAuthTokenRefresher refresher = new McpOAuthTokenStore.HttpOAuthTokenRefresher(
                    java.net.http.HttpClient.newHttpClient(), env::get, clock);
            McpOAuthTokenStore store = new McpOAuthTokenStore(clock, refresher);

            McpServerConfig config = McpServerConfig.builder()
                    .name("http-oauth")
                    .transport(McpServerConfig.Transport.SSE)
                    .url("http://127.0.0.1:" + port + "/sse")
                    .oauth(new McpServerConfig.OAuthConfig(
                            true,
                            "http://127.0.0.1:" + port + "/oauth/token",
                            "test-client",
                            "${TEST_OAUTH_SECRET}",
                            "tools:read",
                            Duration.ofSeconds(30)))
                    .build();

            McpOAuthTokenStore.OAuthToken first = store.getOrRefresh("emp-a", config);
            assertEquals("http-tok-1", first.accessToken());

            clock.advance(Duration.ofSeconds(280));
            McpOAuthTokenStore.OAuthToken second = store.getOrRefresh("emp-a", config);
            assertEquals("http-tok-2", second.accessToken());
            assertEquals("rt-2", second.refreshToken());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsMissingProviderWhenNoValidCachedTokenExists() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        McpOAuthTokenStore store = new McpOAuthTokenStore(clock);
        McpServerConfig config = McpServerConfig.builder()
                .name("no-provider")
                .transport(McpServerConfig.Transport.SSE)
                .url("https://mcp.example.com/sse")
                .build();

        WakerException ex = assertThrows(WakerException.class, () -> store.getOrRefresh("emp-1", config));
        assertEquals(ErrorCode.UNAUTHORIZED, ex.errorCode());
    }

    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(now -> now.plus(delta));
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
