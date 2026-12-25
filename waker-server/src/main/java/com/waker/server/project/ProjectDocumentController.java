package com.waker.server.project;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.server.auth.AuthContext;
import com.waker.server.workspace.WorkspaceFileStore;
import com.waker.storage.project.ProjectDocumentRecord;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * REST endpoints for project shelf documents ({@code /api/projects/{projectId}/documents}).
 */
@RestController
@RequestMapping("/api/projects/{projectId}/documents")
public final class ProjectDocumentController {

    private static final String SANDBOX_CSP =
            "sandbox; default-src 'none'; style-src 'unsafe-inline'; img-src data:; font-src data:; base-uri 'none'; form-action 'none'";

    private final ProjectDocumentService documentService;

    public ProjectDocumentController(ProjectDocumentService documentService) {
        this.documentService = Objects.requireNonNull(documentService, "documentService must not be null");
    }

    @GetMapping
    public Map<String, Object> list(
            @PathVariable("projectId") String projectId,
            @RequestParam(name = "limit", defaultValue = "100") int limit,
            @RequestParam(name = "offset", defaultValue = "0") int offset) {
        String userId = AuthContext.requireCurrentUser().userId();
        ProjectDocumentService.DocumentListPage page = documentService.listActive(projectId, userId, limit, offset);
        List<Map<String, Object>> docs = page.documents().stream()
                .map(ProjectDocumentController::toDocumentResponse)
                .toList();
        return Map.of("documents", docs, "total", page.total(), "limit", page.limit(), "offset", page.offset());
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> upload(
            @PathVariable("projectId") String projectId, @RequestParam("file") MultipartFile file) {
        String userId = AuthContext.requireCurrentUser().userId();
        if (file == null || file.isEmpty()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Uploaded file must not be empty");
        }
        try {
            ProjectDocumentService.UploadResult result = documentService.upload(
                    projectId, userId, file.getOriginalFilename(), file.getBytes(), null, null, null);
            HttpStatus status = result.deduplicated() ? HttpStatus.OK : HttpStatus.CREATED;
            return ResponseEntity.status(status)
                    .body(Map.of(
                            "document", toDocumentResponse(result.document()), "deduplicated", result.deduplicated()));
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to read uploaded file", ex);
        }
    }

    @PostMapping("/from-thread")
    public ResponseEntity<Map<String, Object>> promoteFromThread(
            @PathVariable("projectId") String projectId, @RequestBody PromoteFromThreadRequest request) {
        String userId = AuthContext.requireCurrentUser().userId();
        if (request == null || request.threadId() == null || request.path() == null) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "thread_id and path are required");
        }
        ProjectDocumentService.UploadResult result = documentService.promoteFromThread(
                projectId, userId, request.threadId(), request.kind(), request.path());
        HttpStatus status = result.deduplicated() ? HttpStatus.OK : HttpStatus.CREATED;
        return ResponseEntity.status(status)
                .body(Map.of("document", toDocumentResponse(result.document()), "deduplicated", result.deduplicated()));
    }

    @PostMapping("/{documentId}/attach-to-thread/{threadId}")
    public Map<String, Object> attachToThread(
            @PathVariable("projectId") String projectId,
            @PathVariable("documentId") String documentId,
            @PathVariable("threadId") String threadId) {
        String userId = AuthContext.requireCurrentUser().userId();
        ProjectDocumentService.AttachedDocument attached =
                documentService.attachToThread(projectId, documentId, threadId, userId);
        return Map.of(
                "filename", attached.filename(),
                "size", attached.size(),
                "virtual_path", attached.virtualPath(),
                "artifact_url", attached.artifactUrl());
    }

    @GetMapping("/{documentId}/content")
    public ResponseEntity<byte[]> readContent(
            @PathVariable("projectId") String projectId,
            @PathVariable("documentId") String documentId,
            @RequestParam(name = "download", defaultValue = "false") boolean download,
            @RequestParam(name = "format", defaultValue = "original") String format) {
        String userId = AuthContext.requireCurrentUser().userId();
        boolean markdown = "markdown".equalsIgnoreCase(format);
        ProjectDocumentService.DocumentContent content =
                documentService.readContent(projectId, documentId, userId, markdown);
        boolean forceDownload = download || content.activeContent();
        String dispositionType = forceDownload ? "attachment" : "inline";
        String encodedName =
                URLEncoder.encode(content.filename(), StandardCharsets.UTF_8).replace("+", "%20");
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(WorkspaceFileStore.resolveResponseMediaType(content.mimeType()));
        headers.setContentLength(content.bytes().length);
        headers.set(HttpHeaders.CONTENT_DISPOSITION, dispositionType + "; filename*=UTF-8''" + encodedName);
        headers.set("X-Content-Type-Options", "nosniff");
        if (!"application/pdf".equalsIgnoreCase(content.mimeType())) {
            headers.set("Content-Security-Policy", SANDBOX_CSP);
        }
        return new ResponseEntity<>(content.bytes(), headers, HttpStatus.OK);
    }

    @DeleteMapping("/{documentId}")
    public ResponseEntity<Void> delete(
            @PathVariable("projectId") String projectId, @PathVariable("documentId") String documentId) {
        String userId = AuthContext.requireCurrentUser().userId();
        documentService.moveToTrash(projectId, documentId, userId);
        return ResponseEntity.noContent().build();
    }

    public static Map<String, Object> toDocumentResponse(ProjectDocumentService.DocumentView view) {
        ProjectDocumentRecord r = view.record();
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", r.id());
        map.put("name", r.name());
        map.put("size_bytes", r.sizeBytes());
        map.put("sha256", r.sha256());
        map.put("mime_type", r.mimeType());
        map.put("source_thread_id", r.sourceThreadId());
        map.put("source_kind", r.sourceKind());
        map.put("source_name", r.sourceName());
        map.put("created_at", r.createdAt() == null ? "" : r.createdAt().toString());
        map.put("updated_at", r.updatedAt() == null ? "" : r.updatedAt().toString());
        map.put("summary", r.summary());
        map.put("content_missing", view.contentMissing());
        return map;
    }

    public record PromoteFromThreadRequest(@JsonProperty("thread_id") String threadId, String kind, String path) {}
}
