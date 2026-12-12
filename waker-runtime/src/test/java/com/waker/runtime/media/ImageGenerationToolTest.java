package com.waker.runtime.media;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ImageGenerationToolTest {

    // Minimal valid PNG header + payload bytes for magic-byte detection
    private static final byte[] SAMPLE_PNG_BYTES = new byte[] {
        (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52
    };

    // Minimal RIFF....WEBP header bytes
    private static final byte[] SAMPLE_WEBP_BYTES =
            new byte[] {'R', 'I', 'F', 'F', 0x10, 0x00, 0x00, 0x00, 'W', 'E', 'B', 'P', 'V', 'P', '8', ' '};

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    @Test
    void openAiBase64GenerationSavesImageToOutputs(@TempDir Path workspaceDir) throws Exception {
        AtomicReference<String> capturedAuth = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();
        AtomicReference<String> capturedPath = new AtomicReference<>();

        String b64 = Base64.getEncoder().encodeToString(SAMPLE_PNG_BYTES);
        String jsonResponse = "{\"data\":[{\"b64_json\":\"" + b64 + "\",\"revised_prompt\":\"A sunlit mountain\"}]}";

        server = startServer("/v1/images/generations", exchange -> {
            capturedPath.set(exchange.getRequestURI().getPath());
            capturedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            writeJsonResponse(exchange, 200, jsonResponse);
        });

        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        ImageGenerationProperties props = new ImageGenerationProperties(
                true, "openai", baseUrl, "sk-test-secret-key", "gpt-image-1", "1024x1024", 60);

        ImageGenerationTool tool = new ImageGenerationTool(props, new HttpImageGenerationClient(), workspaceDir);
        Map<String, Object> result = tool.generateImage("A mountain at sunrise", "1024x1024", "sunrise_banner");

        assertThat(capturedPath.get()).isEqualTo("/v1/images/generations");
        assertThat(capturedAuth.get()).isEqualTo("Bearer sk-test-secret-key");
        assertThat(capturedBody.get())
                .contains("\"model\":\"gpt-image-1\"")
                .contains("\"prompt\":\"A mountain at sunrise\"")
                .contains("\"size\":\"1024x1024\"")
                .doesNotContain("reasoning_effort");

        assertThat(result)
                .containsEntry("status", "ok")
                .containsEntry("path", "outputs/sunrise_banner.png")
                .containsEntry("filename", "sunrise_banner.png")
                .containsEntry("mime_type", "image/png")
                .containsEntry("size_bytes", SAMPLE_PNG_BYTES.length)
                .containsEntry("revised_prompt", "A sunlit mountain");

        Path savedFile = workspaceDir.resolve("outputs/sunrise_banner.png");
        assertThat(savedFile).exists();
        assertThat(Files.readAllBytes(savedFile)).isEqualTo(SAMPLE_PNG_BYTES);
    }

    @Test
    void openAiUrlDownloadBlocksLoopbackSsrf(@TempDir Path workspaceDir) throws Exception {
        AtomicInteger secretHits = new AtomicInteger();

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String loopbackImageUrl = "http://127.0.0.1:" + port + "/internal-secret.png";
        server.createContext("/v1/images/generations", exchange -> {
            String json = "{\"data\":[{\"url\":\"" + loopbackImageUrl + "\"}]}";
            writeJsonResponse(exchange, 200, json);
        });
        server.createContext("/internal-secret.png", exchange -> {
            secretHits.incrementAndGet();
            exchange.sendResponseHeaders(200, SAMPLE_PNG_BYTES.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(SAMPLE_PNG_BYTES);
            }
        });
        server.start();

        String baseUrl = "http://127.0.0.1:" + port + "/v1";
        ImageGenerationProperties props =
                new ImageGenerationProperties(true, "openai", baseUrl, "sk-ssrf-test", "gpt-image-1", "1024x1024", 30);

        ImageGenerationTool tool = new ImageGenerationTool(props, new HttpImageGenerationClient(), workspaceDir);

        assertThatThrownBy(() -> tool.generateImage("Test SSRF", null, "ssrf.png"))
                .isInstanceOf(WakerException.class)
                .extracting(ex -> ((WakerException) ex).errorCode())
                .isEqualTo(ErrorCode.FORBIDDEN);
        assertThat(secretHits.get()).isZero();
    }

    @Test
    void geminiInlineDataGenerationSavesImageWithDetectedExtension(@TempDir Path workspaceDir) throws Exception {
        AtomicReference<String> capturedUri = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();

        String b64 = Base64.getEncoder().encodeToString(SAMPLE_WEBP_BYTES);
        String jsonResponse = "{"
                + "\"candidates\":[{"
                + "\"content\":{\"parts\":["
                + "{\"text\":\"Generated futuristic city\"},"
                + "{\"inlineData\":{\"mimeType\":\"image/webp\",\"data\":\"" + b64 + "\"}}"
                + "]}"
                + "}]"
                + "}";

        server = startServer("/v1beta/models/gemini-2.5-flash-image:generateContent", exchange -> {
            capturedUri.set(exchange.getRequestURI().toString());
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            writeJsonResponse(exchange, 200, jsonResponse);
        });

        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        ImageGenerationProperties props = new ImageGenerationProperties(
                true, "gemini", baseUrl, "gm-secret-api-key", "gemini-2.5-flash-image", "1024x1024", 60);

        ImageGenerationTool tool = new ImageGenerationTool(props, new HttpImageGenerationClient(), workspaceDir);
        Map<String, Object> result = tool.generateImage("Futuristic neon city", null, "cyber_city");

        assertThat(capturedUri.get())
                .isEqualTo("/v1beta/models/gemini-2.5-flash-image:generateContent?key=gm-secret-api-key");
        assertThat(capturedBody.get())
                .contains("\"Futuristic neon city\"")
                .contains("\"IMAGE\"")
                .doesNotContain("reasoning_effort");

        assertThat(result)
                .containsEntry("status", "ok")
                .containsEntry("path", "outputs/cyber_city.webp")
                .containsEntry("mime_type", "image/webp")
                .containsEntry("size_bytes", SAMPLE_WEBP_BYTES.length)
                .containsEntry("revised_prompt", "Generated futuristic city");

        Path savedFile = workspaceDir.resolve("outputs/cyber_city.webp");
        assertThat(savedFile).exists();
        assertThat(Files.readAllBytes(savedFile)).isEqualTo(SAMPLE_WEBP_BYTES);
    }

    @Test
    void unconfiguredPropertiesReturnFriendlyChineseMessageWithoutCallingClient(@TempDir Path workspaceDir) {
        AtomicInteger calls = new AtomicInteger();
        ImageGenerationClient stubClient = (prompt, size, props) -> {
            calls.incrementAndGet();
            return new ImageGenerationClient.GeneratedImage(SAMPLE_PNG_BYTES, "image/png", null);
        };

        ImageGenerationTool disabledTool =
                new ImageGenerationTool(ImageGenerationProperties.defaults(), stubClient, workspaceDir);
        Map<String, Object> disabledResult = disabledTool.generateImage("Draw a cat", null, null);

        assertThat(disabledResult).containsEntry("status", "unconfigured");
        assertThat(String.valueOf(disabledResult.get("message"))).contains("IMAGE_GENERATION_API_KEY");
        assertThat(calls.get()).isZero();

        ImageGenerationProperties blankKeyProps =
                new ImageGenerationProperties(true, "openai", null, "   ", null, null, 60);
        ImageGenerationTool blankKeyTool = new ImageGenerationTool(blankKeyProps, stubClient, workspaceDir);
        Map<String, Object> blankKeyResult = blankKeyTool.generateImage("Draw a dog", null, null);

        assertThat(blankKeyResult).containsEntry("status", "unconfigured");
        assertThat(String.valueOf(blankKeyResult.get("message"))).contains("IMAGE_GENERATION_API_KEY");
        assertThat(calls.get()).isZero();
    }

    @Test
    void illegalFilenamesAreSanitizedAndConfinedToOutputsDirectory(@TempDir Path workspaceDir) throws Exception {
        ImageGenerationClient stubClient =
                (prompt, size, props) -> new ImageGenerationClient.GeneratedImage(SAMPLE_PNG_BYTES, "image/png", null);
        ImageGenerationProperties props =
                new ImageGenerationProperties(true, "openai", null, "sk-valid-key", "gpt-image-1", "1024x1024", 60);

        ImageGenerationTool tool = new ImageGenerationTool(props, stubClient, workspaceDir);
        Path outputsDir = workspaceDir.resolve("outputs").toAbsolutePath().normalize();

        // Path traversal attempt
        Map<String, Object> traversalResult = tool.generateImage("Test 1", null, "../../etc/passwd");
        String traversalFilename = String.valueOf(traversalResult.get("filename"));
        assertThat(traversalFilename)
                .doesNotContain("..")
                .doesNotContain("/")
                .doesNotContain("\\")
                .endsWith(".png");
        Path traversalSaved = outputsDir.resolve(traversalFilename).normalize();
        assertThat(traversalSaved.getParent()).isEqualTo(outputsDir);
        assertThat(traversalSaved).exists();

        // Control chars and separators
        Map<String, Object> controlResult = tool.generateImage("Test 2", null, "sub/dir\\bad\u0000name\r\n.txt");
        String controlFilename = String.valueOf(controlResult.get("filename"));
        assertThat(controlFilename)
                .doesNotContain("/")
                .doesNotContain("\\")
                .doesNotContain("\u0000")
                .doesNotContain("\r")
                .doesNotContain("\n")
                .endsWith(".png");
        assertThat(outputsDir.resolve(controlFilename)).exists();

        // Default random filename when null or blank
        Map<String, Object> defaultResult = tool.generateImage("Test 3", null, "   ");
        String defaultFilename = String.valueOf(defaultResult.get("filename"));
        assertThat(defaultFilename).matches("^generated_[0-9a-f]{8}\\.png$");
        assertThat(outputsDir.resolve(defaultFilename)).exists();
    }

    @Test
    void propertiesClampTimeoutAndRedactApiKeyInToString() {
        ImageGenerationProperties props =
                new ImageGenerationProperties(true, "OPENAI", null, "sk-super-secret", null, null, 999);

        assertThat(props.isConfigured()).isTrue();
        assertThat(props.provider()).isEqualTo("openai");
        assertThat(props.baseUrl()).isEqualTo(ImageGenerationProperties.DEFAULT_OPENAI_BASE_URL);
        assertThat(props.model()).isEqualTo(ImageGenerationProperties.DEFAULT_MODEL);
        assertThat(props.defaultSize()).isEqualTo(ImageGenerationProperties.DEFAULT_SIZE);
        assertThat(props.timeoutSeconds()).isEqualTo(ImageGenerationProperties.MAX_TIMEOUT_SECONDS);
        assertThat(props.toString()).doesNotContain("sk-super-secret").contains("<redacted>");
    }

    private static HttpServer startServer(String contextPath, com.sun.net.httpserver.HttpHandler handler)
            throws IOException {
        HttpServer httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.createContext(contextPath, handler);
        httpServer.start();
        return httpServer;
    }

    private static void writeJsonResponse(com.sun.net.httpserver.HttpExchange exchange, int status, String json)
            throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
