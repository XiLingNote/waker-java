package com.waker.runtime.media;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * AgentScope {@code @Tool} adapter for secure host-side AI image generation.
 *
 * <p>Generated images are persisted under {@code <workspaceDir>/outputs/} with sanitized filenames
 * so API keys remain strictly on the host runtime while outputs stay previewable inside the workspace.
 */
public final class ImageGenerationTool {

    private static final String OUTPUTS_DIR_NAME = "outputs";
    private static final int MAX_BASENAME_LENGTH = 80;
    private static final Set<String> ALLOWED_EXTENSIONS = Set.of(".png", ".jpg", ".jpeg", ".webp");
    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\p{Cntrl}]");
    private static final Pattern UNSAFE_CHARS = Pattern.compile("[^a-zA-Z0-9._-]");
    private static final Pattern MULTI_UNDERSCORES = Pattern.compile("_+");
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final ImageGenerationProperties properties;
    private final ImageGenerationClient client;
    private final Path workspaceDir;

    public ImageGenerationTool(ImageGenerationProperties properties, ImageGenerationClient client, Path workspaceDir) {
        this.properties = properties == null ? ImageGenerationProperties.defaults() : properties;
        this.client = Objects.requireNonNull(client, "client must not be null");
        this.workspaceDir = Objects.requireNonNull(workspaceDir, "workspaceDir must not be null")
                .toAbsolutePath()
                .normalize();
    }

    @Tool(
            name = "generate_image",
            description =
                    "Generate an image from a text prompt using the configured backend image generation model and save it to outputs/ for preview.",
            readOnly = false)
    public Map<String, Object> generateImage(
            @ToolParam(name = "prompt", description = "Text prompt describing the image to generate") String prompt,
            @ToolParam(
                            name = "size",
                            description = "Optional image size such as 1024x1024, 1536x1024, or 1024x1536",
                            required = false)
                    String size,
            @ToolParam(
                            name = "filename",
                            description =
                                    "Optional filename saved under outputs/ (e.g. poster.png); defaults to generated_<random>.png",
                            required = false)
                    String filename) {
        if (!properties.isConfigured()) {
            Map<String, Object> unconfigured = new LinkedHashMap<>();
            unconfigured.put("status", "unconfigured");
            unconfigured.put("message", "AI 文生图功能尚未配置。请在服务端 .env 文件中配置 IMAGE_GENERATION_API_KEY（并开启文生图开关）后重试。");
            return unconfigured;
        }

        if (prompt == null || prompt.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "prompt must not be blank");
        }

        ImageGenerationClient.GeneratedImage generated = client.generate(prompt.trim(), size, properties);
        String safeFilename = sanitizeFilename(filename, generated.mimeType());

        Path outputsDir = workspaceDir.resolve(OUTPUTS_DIR_NAME).normalize();
        Path targetPath = outputsDir.resolve(safeFilename).normalize();
        if (!targetPath.startsWith(outputsDir) || !outputsDir.equals(targetPath.getParent())) {
            throw new WakerException(ErrorCode.FORBIDDEN, "Refused to write generated image outside outputs directory");
        }

        try {
            Files.createDirectories(outputsDir);
            Files.write(targetPath, generated.bytes());
        } catch (IOException ex) {
            throw new WakerException(
                    ErrorCode.INTERNAL_ERROR, "Failed to save generated image to outputs/" + safeFilename, ex);
        }

        String relativePath = OUTPUTS_DIR_NAME + "/" + safeFilename;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "ok");
        result.put("path", relativePath);
        result.put("filename", safeFilename);
        result.put("mime_type", generated.mimeType());
        result.put("size_bytes", generated.bytes().length);
        result.put("provider", properties.provider());
        result.put("model", properties.model());
        if (generated.revisedPrompt() != null) {
            result.put("revised_prompt", generated.revisedPrompt());
        }
        result.put(
                "message",
                "图片已生成并保存至 " + relativePath + "（" + generated.bytes().length + " bytes，" + generated.mimeType()
                        + "），可在工作区预览。");
        return result;
    }

    static String sanitizeFilename(String rawFilename, String mimeType) {
        String defaultExt = extensionForMimeType(mimeType);
        if (rawFilename == null || rawFilename.isBlank()) {
            return defaultGeneratedFilename(defaultExt);
        }

        String cleaned = CONTROL_CHARS.matcher(rawFilename).replaceAll("").trim();
        if (cleaned.isEmpty()) {
            return defaultGeneratedFilename(defaultExt);
        }

        // Reject path traversal sequences and path separators by stripping directory components and unsafe characters
        cleaned = cleaned.replace("..", "_").replace('/', '_').replace('\\', '_');
        cleaned = UNSAFE_CHARS.matcher(cleaned).replaceAll("_");
        cleaned = MULTI_UNDERSCORES.matcher(cleaned).replaceAll("_");

        while (cleaned.startsWith(".") || cleaned.startsWith("_")) {
            cleaned = cleaned.substring(1);
        }
        while (cleaned.endsWith(".") || cleaned.endsWith("_")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }

        if (cleaned.isEmpty()) {
            return defaultGeneratedFilename(defaultExt);
        }

        String extension = "";
        String baseName = cleaned;
        int lastDot = cleaned.lastIndexOf('.');
        if (lastDot > 0) {
            String candidateExt = cleaned.substring(lastDot).toLowerCase(Locale.ROOT);
            if (ALLOWED_EXTENSIONS.contains(candidateExt)) {
                extension = candidateExt;
                baseName = cleaned.substring(0, lastDot);
            }
        }

        baseName = baseName.replace('.', '_');
        baseName = MULTI_UNDERSCORES.matcher(baseName).replaceAll("_");
        while (baseName.startsWith("_")) {
            baseName = baseName.substring(1);
        }
        while (baseName.endsWith("_")) {
            baseName = baseName.substring(0, baseName.length() - 1);
        }

        if (baseName.isEmpty()) {
            return defaultGeneratedFilename(extension.isEmpty() ? defaultExt : extension);
        }

        if (baseName.length() > MAX_BASENAME_LENGTH) {
            baseName = baseName.substring(0, MAX_BASENAME_LENGTH);
        }

        String finalExt = extension.isEmpty() ? defaultExt : extension;
        return baseName + finalExt;
    }

    private static String defaultGeneratedFilename(String extension) {
        byte[] randomBytes = new byte[4];
        SECURE_RANDOM.nextBytes(randomBytes);
        return "generated_" + HexFormat.of().formatHex(randomBytes) + extension;
    }

    private static String extensionForMimeType(String mimeType) {
        if (mimeType == null) {
            return ".png";
        }
        String normalized = mimeType.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "image/jpeg", "image/jpg" -> ".jpg";
            case "image/webp" -> ".webp";
            default -> ".png";
        };
    }
}
