package com.waker.server.workspace;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.server.auth.AuthContext;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for thread artifact preview, update, and ZIP download ({@code /api/threads/{threadId}/artifacts/**}).
 */
@RestController
@RequestMapping("/api/threads/{threadId}/artifacts")
public final class ArtifactController {

    private static final String SANDBOX_CSP =
            "sandbox; default-src 'none'; style-src 'unsafe-inline'; img-src data:; font-src data:; base-uri 'none'; form-action 'none'";

    private final ArtifactService artifactService;

    public ArtifactController(ArtifactService artifactService) {
        this.artifactService = Objects.requireNonNull(artifactService, "artifactService must not be null");
    }

    @GetMapping
    public Map<String, Object> list(@PathVariable("threadId") String threadId) {
        String userId = AuthContext.requireCurrentUser().userId();
        List<Map<String, Object>> artifacts = artifactService.listArtifacts(threadId, userId);
        return Map.of("artifacts", artifacts, "count", artifacts.size());
    }

    @GetMapping("/archive")
    public ResponseEntity<byte[]> downloadArchive(@PathVariable("threadId") String threadId) {
        String userId = AuthContext.requireCurrentUser().userId();
        byte[] zipBytes = artifactService.buildZipArchive(threadId, userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/zip"));
        headers.setContentLength(zipBytes.length);
        headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"artifacts-" + threadId + ".zip\"");
        headers.set("X-Content-Type-Options", "nosniff");
        return new ResponseEntity<>(zipBytes, headers, HttpStatus.OK);
    }

    @GetMapping("/**")
    public ResponseEntity<byte[]> getArtifact(
            @PathVariable("threadId") String threadId,
            @RequestParam(name = "download", defaultValue = "false") boolean download,
            HttpServletRequest request) {
        String userId = AuthContext.requireCurrentUser().userId();
        String relPath = extractTailPath(request, threadId);
        ArtifactService.ArtifactFile file = artifactService.readArtifact(threadId, userId, relPath);
        boolean forceDownload = download || file.activeContent();
        String dispositionType = forceDownload ? "attachment" : "inline";
        String encodedName =
                URLEncoder.encode(file.filename(), StandardCharsets.UTF_8).replace("+", "%20");
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(WorkspaceFileStore.resolveResponseMediaType(file.mimeType()));
        headers.setContentLength(file.bytes().length);
        headers.set(HttpHeaders.CONTENT_DISPOSITION, dispositionType + "; filename*=UTF-8''" + encodedName);
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("ETag", "\"" + file.sha256() + "\"");
        if (!"application/pdf".equalsIgnoreCase(file.mimeType())) {
            headers.set("Content-Security-Policy", SANDBOX_CSP);
        }
        return new ResponseEntity<>(file.bytes(), headers, HttpStatus.OK);
    }

    @PutMapping("/**")
    public Map<String, Object> updateArtifact(
            @PathVariable("threadId") String threadId,
            @RequestBody ArtifactUpdateRequest request,
            HttpServletRequest servletRequest) {
        String userId = AuthContext.requireCurrentUser().userId();
        String relPath = extractTailPath(servletRequest, threadId);
        ArtifactService.ArtifactUpdateResult result = artifactService.updateTextArtifact(
                threadId,
                userId,
                relPath,
                request == null ? null : request.content(),
                request == null ? null : request.expectedSha256());
        return Map.of(
                "path", result.path(),
                "size", result.size(),
                "sha256", result.sha256(),
                "updated_at", result.updatedAt().toString());
    }

    private String extractTailPath(HttpServletRequest request, String threadId) {
        String uri = request.getRequestURI();
        String prefix = "/api/threads/" + threadId + "/artifacts/";
        int idx = uri.indexOf(prefix);
        if (idx < 0) {
            return "";
        }
        String rawTail = uri.substring(idx + prefix.length());
        try {
            return URLDecoder.decode(rawTail, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Malformed artifact path encoding", ex);
        }
    }

    public record ArtifactUpdateRequest(String content, @JsonProperty("expected_sha256") String expectedSha256) {}
}
