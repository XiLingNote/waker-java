package com.waker.server.project;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.limiter.PriorityLlmLimiter;
import com.waker.common.trace.TraceContext;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.runtime.llm.LlmPriorityContext;
import com.waker.runtime.llm.WakerLlmModelFactory;
import com.waker.server.workspace.ThreadWorkspaceAccessService;
import com.waker.server.workspace.WorkspaceFileStore;
import com.waker.server.workspace.WorkspaceStorageProperties;
import com.waker.storage.project.ProjectDocumentRecord;
import com.waker.storage.project.ProjectDocumentRepository;
import com.waker.storage.project.ProjectRecord;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Manages project shelf documents: upload size limits, SHA-256 deduplication, Markdown companion conversion,
 * async summary generation via virtual threads, thread promotion/attachment, and soft-delete to trash.
 */
@Service
public final class ProjectDocumentService {

    private static final Logger log = LoggerFactory.getLogger(ProjectDocumentService.class);

    private final ProjectService projectService;
    private final ProjectDocumentRepository documentRepository;
    private final ThreadWorkspaceAccessService threadAccess;
    private final WorkspaceFileStore fileStore;
    private final WorkspaceStorageProperties properties;
    private final WakerLlmModelFactory modelFactory;
    private final WakerRuntimeProperties runtimeProperties;
    private final ExecutorService summaryExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final ConcurrentHashMap<String, ReentrantLock> blobWriteLocks = new ConcurrentHashMap<>();

    public ProjectDocumentService(
            ProjectService projectService,
            ProjectDocumentRepository documentRepository,
            ThreadWorkspaceAccessService threadAccess,
            WorkspaceFileStore fileStore,
            WorkspaceStorageProperties properties,
            ObjectProvider<WakerLlmModelFactory> modelFactoryProvider,
            ObjectProvider<WakerRuntimeProperties> runtimePropertiesProvider) {
        this.projectService = Objects.requireNonNull(projectService, "projectService must not be null");
        this.documentRepository = Objects.requireNonNull(documentRepository, "documentRepository must not be null");
        this.threadAccess = Objects.requireNonNull(threadAccess, "threadAccess must not be null");
        this.fileStore = Objects.requireNonNull(fileStore, "fileStore must not be null");
        this.properties = properties == null ? WorkspaceStorageProperties.defaults() : properties;
        this.modelFactory = modelFactoryProvider == null ? null : modelFactoryProvider.getIfAvailable();
        this.runtimeProperties = runtimePropertiesProvider == null
                ? WakerRuntimeProperties.defaults()
                : runtimePropertiesProvider.getIfAvailable(WakerRuntimeProperties::defaults);
    }

    public DocumentListPage listActive(String projectId, String userId, int limit, int offset) {
        projectService.requireOwned(projectId, userId);
        List<ProjectDocumentRecord> rows = documentRepository.listActiveByProject(projectId, userId, limit, offset);
        int total = documentRepository.countActiveByProject(projectId, userId);
        List<DocumentView> views = rows.stream()
                .map(row -> new DocumentView(row, isContentMissing(row)))
                .toList();
        return new DocumentListPage(views, total, limit, offset);
    }

    public UploadResult upload(
            String projectId,
            String userId,
            String rawFilename,
            byte[] bytes,
            String sourceThreadId,
            String sourceKind,
            String sourceName) {
        projectService.requireOwnedActive(projectId, userId);
        if (bytes == null) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Uploaded file content must not be null");
        }
        if (bytes.length > properties.maxUploadFileBytes()) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "File exceeds maximum allowed size of " + properties.maxUploadFileBytes() + " bytes");
        }

        String safeName = fileStore.normalizeFilename(rawFilename);
        String sha256 = fileStore.sha256Hex(bytes);

        Optional<ProjectDocumentRecord> existing =
                documentRepository.findActiveByProjectAndSha256(projectId, userId, sha256);
        if (existing.isPresent()) {
            return new UploadResult(new DocumentView(existing.get(), isContentMissing(existing.get())), true);
        }

        Path objectsDir = fileStore.projectObjectsDir(userId);
        fileStore.ensureDirectory(objectsDir);
        Path originalPath = objectsDir.resolve(sha256 + ".bin");
        Path mdPath = null;
        String markdownRelpath = null;
        String markdownText = null;

        ReentrantLock blobLock = blobWriteLocks.computeIfAbsent(userId + "::" + sha256, ignored -> new ReentrantLock());
        blobLock.lock();
        try {
            writeFileIfAbsent(originalPath, bytes);
            if (fileStore.isConvertibleToMarkdown(safeName, bytes)) {
                markdownText = fileStore.convertToMarkdown(safeName, bytes);
                mdPath = objectsDir.resolve(sha256 + ".md");
                writeFileIfAbsent(mdPath, markdownText.getBytes(StandardCharsets.UTF_8));
                markdownRelpath = fileStore.toRelativePath(mdPath);
            }
        } finally {
            blobLock.unlock();
        }

        String mimeType = fileStore.detectMimeType(safeName, bytes);
        String initialSummary = (markdownText != null && !markdownText.isBlank())
                ? buildDeterministicSummary(markdownText, 1200)
                : null;
        Instant now = Instant.now();
        String docId = UUID.randomUUID().toString();
        ProjectDocumentRecord record = new ProjectDocumentRecord(
                docId,
                projectId,
                userId,
                safeName,
                bytes.length,
                sha256,
                mimeType,
                fileStore.toRelativePath(originalPath),
                markdownRelpath,
                initialSummary,
                sourceThreadId,
                sourceKind,
                sourceName,
                null,
                null,
                null,
                now,
                now);
        documentRepository.create(record);

        if (markdownText != null && !markdownText.isBlank()) {
            scheduleAsyncSummary(docId, safeName, markdownText);
        }

        return new UploadResult(new DocumentView(record, false), false);
    }

    public UploadResult promoteFromThread(
            String projectId, String userId, String threadId, String sourceKind, String relativePath) {
        projectService.requireOwnedActive(projectId, userId);
        threadAccess.checkReadableIfExists(threadId, userId);
        String kind = (sourceKind == null || sourceKind.isBlank())
                ? "upload"
                : sourceKind.trim().toLowerCase(Locale.ROOT);
        Path baseDir =
                "artifact".equals(kind) ? fileStore.threadArtifactsDir(threadId) : fileStore.threadUploadsDir(threadId);
        Path target = fileStore.resolveUnderDir(baseDir, relativePath);
        if (!Files.isRegularFile(target)) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Thread file not found: " + relativePath);
        }
        try {
            byte[] bytes = Files.readAllBytes(target);
            String filename = target.getFileName().toString();
            return upload(projectId, userId, filename, bytes, threadId, kind, relativePath);
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to read thread file", ex);
        }
    }

    public AttachedDocument attachToThread(String projectId, String documentId, String threadId, String userId) {
        projectService.requireOwned(projectId, userId);
        threadAccess.ensureOwnedThread(threadId, userId);
        ProjectDocumentRecord doc = documentRepository
                .findActiveByIdAndProject(documentId, projectId, userId)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Document not found: " + documentId));
        Path src = fileStore.resolveRelativeSafe(doc.storedRelpath());
        if (!Files.isRegularFile(src)) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Document content missing on disk");
        }
        Path uploadsDir = fileStore.threadUploadsDir(threadId);
        fileStore.ensureDirectory(uploadsDir);
        ReentrantLock threadLock =
                blobWriteLocks.computeIfAbsent("thread::" + threadId, ignored -> new ReentrantLock());
        threadLock.lock();
        try {
            String targetName = claimUniqueFilename(uploadsDir, doc.name());
            Path dst = fileStore.resolveUnderDir(uploadsDir, targetName);
            byte[] bytes = Files.readAllBytes(src);
            Files.write(dst, bytes);
            String virtualPath = "/mnt/user-data/uploads/" + targetName;
            String artifactUrl = "/api/threads/" + threadId + "/artifacts/uploads/" + targetName;
            return new AttachedDocument(targetName, bytes.length, virtualPath, artifactUrl);
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to attach document to thread", ex);
        } finally {
            threadLock.unlock();
        }
    }

    public DocumentContent readContent(String projectId, String documentId, String userId, boolean markdown) {
        projectService.requireOwned(projectId, userId);
        ProjectDocumentRecord doc = documentRepository
                .findActiveByIdAndProject(documentId, projectId, userId)
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Document not found: " + documentId));
        String relpath = (markdown && doc.markdownRelpath() != null) ? doc.markdownRelpath() : doc.storedRelpath();
        String mimeType = (markdown && doc.markdownRelpath() != null) ? "text/markdown" : doc.mimeType();
        String filename = (markdown && doc.markdownRelpath() != null) ? doc.name() + ".md" : doc.name();
        Path path = fileStore.resolveRelativeSafe(relpath);
        if (!Files.isRegularFile(path)) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Document content missing on disk");
        }
        try {
            byte[] bytes = Files.readAllBytes(path);
            return new DocumentContent(filename, mimeType, bytes, fileStore.isActiveContentMime(mimeType));
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to read document content", ex);
        }
    }

    public void moveToTrash(String projectId, String documentId, String userId) {
        ProjectRecord project = projectService.requireOwned(projectId, userId);
        int updated = documentRepository.moveToTrash(documentId, projectId, userId, project.name());
        if (updated == 0) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Document not found: " + documentId);
        }
    }

    public boolean isContentMissing(ProjectDocumentRecord doc) {
        if (doc == null || doc.storedRelpath() == null) {
            return true;
        }
        try {
            Path path = fileStore.resolveRelativeSafe(doc.storedRelpath());
            return !Files.isRegularFile(path) || Files.size(path) != doc.sizeBytes();
        } catch (Exception ex) {
            return true;
        }
    }

    private void scheduleAsyncSummary(String docId, String filename, String markdownText) {
        TraceContext trace = TraceContext.current();
        String snippet = markdownText.length() > 3000 ? markdownText.substring(0, 3000) : markdownText;
        summaryExecutor.submit(trace.wrap(() -> {
            String summary = generateSummaryBestEffort(filename, snippet);
            if (summary != null && !summary.isBlank()) {
                documentRepository.updateSummary(docId, summary);
            }
        }));
    }

    private String generateSummaryBestEffort(String filename, String snippet) {
        String apiKey =
                runtimeProperties.llm() != null ? runtimeProperties.llm().apiKey() : "";
        if (modelFactory != null && apiKey != null && !apiKey.isBlank() && !"test-placeholder-key".equals(apiKey)) {
            try {
                Model model = modelFactory.createModel(runtimeProperties.defaultModel());
                List<Msg> messages = List.of(
                        Msg.builder()
                                .role(MsgRole.SYSTEM)
                                .textContent(
                                        "Summarize the document in one concise sentence (<= 140 chars). Output plain text only.")
                                .build(),
                        Msg.builder()
                                .role(MsgRole.USER)
                                .textContent("Filename: " + filename + "\n\nContent:\n" + snippet)
                                .build());
                GenerateOptions options =
                        GenerateOptions.builder().temperature(0.1).maxTokens(80).build();
                List<ChatResponse> chunks = model.stream(messages, List.of(), options)
                        .contextWrite(LlmPriorityContext.reactorContext(PriorityLlmLimiter.Priority.BACKGROUND))
                        .collectList()
                        .block(Duration.ofSeconds(5));
                String text = extractText(chunks);
                if (!text.isBlank()) {
                    String cleaned = text.replaceAll("\\s+", " ").trim();
                    String concise = cleaned.length() <= 200 ? cleaned : cleaned.substring(0, 200);
                    String excerpt = buildDeterministicSummary(snippet, 1000);
                    return excerpt.isBlank() ? concise : concise + "\n" + excerpt;
                }
            } catch (Exception ex) {
                log.debug("Async summary LLM fallback for {}: {}", filename, ex.getMessage());
            }
        }
        return buildDeterministicSummary(snippet, 1200);
    }

    private static String buildDeterministicSummary(String rawText, int maxChars) {
        if (rawText == null || rawText.isBlank()) {
            return "";
        }
        String fallback =
                rawText.replaceAll("#+\\s*", "").replaceAll("\\s+", " ").trim();
        return fallback.length() <= maxChars ? fallback : fallback.substring(0, maxChars) + "...";
    }

    private static String extractText(List<ChatResponse> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ChatResponse chunk : chunks) {
            if (chunk == null || chunk.getContent() == null) {
                continue;
            }
            for (ContentBlock block : chunk.getContent()) {
                if (block instanceof TextBlock tb && tb.getText() != null) {
                    sb.append(tb.getText());
                }
            }
        }
        return sb.toString();
    }

    private void writeFileIfAbsent(Path path, byte[] bytes) {
        if (Files.exists(path)) {
            return;
        }
        try {
            Files.write(path, bytes);
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to persist document file", ex);
        }
    }

    private String claimUniqueFilename(Path dir, String preferred) {
        String safe = fileStore.normalizeFilename(preferred);
        if (!Files.exists(dir.resolve(safe))) {
            return safe;
        }
        int dot = safe.lastIndexOf('.');
        String stem = dot > 0 ? safe.substring(0, dot) : safe;
        String ext = dot > 0 ? safe.substring(dot) : "";
        for (int i = 1; i <= 1000; i++) {
            String candidate = stem + "_" + i + ext;
            if (!Files.exists(dir.resolve(candidate))) {
                return candidate;
            }
        }
        return UUID.randomUUID() + ext;
    }

    @PreDestroy
    public void shutdown() {
        summaryExecutor.shutdownNow();
    }

    public record DocumentView(ProjectDocumentRecord record, boolean contentMissing) {}

    public record DocumentListPage(List<DocumentView> documents, int total, int limit, int offset) {}

    public record UploadResult(DocumentView document, boolean deduplicated) {}

    public record AttachedDocument(String filename, long size, String virtualPath, String artifactUrl) {}

    public record DocumentContent(String filename, String mimeType, byte[] bytes, boolean activeContent) {}
}
