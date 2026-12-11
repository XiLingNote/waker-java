package com.waker.server.share;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.server.auth.AuthContext;
import com.waker.server.workspace.ArtifactService;
import com.waker.storage.share.ThreadShareRecord;
import com.waker.storage.thread.ThreadMetaRecord;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URLDecoder;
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

/**
 * REST endpoints for thread sharing, public read snapshots, shared artifacts, and authenticated fork import.
 */
@RestController
@RequestMapping("/api")
public final class ShareController {

    private static final String SANDBOX_CSP =
            "sandbox; default-src 'none'; style-src 'unsafe-inline'; img-src data:; font-src data:; base-uri 'none'; form-action 'none'";

    private final ShareService shareService;

    public ShareController(ShareService shareService) {
        this.shareService = Objects.requireNonNull(shareService, "shareService must not be null");
    }

    @PostMapping("/threads/{threadId}/shares")
    public ResponseEntity<Map<String, Object>> create(
            @PathVariable("threadId") String threadId, @RequestBody(required = false) ShareCreateRequest request) {
        String userId = AuthContext.requireCurrentUser().userId();
        ThreadShareRecord created = shareService.createShare(
                threadId,
                userId,
                request == null ? null : request.checkpointId(),
                request == null ? null : request.expiresInSeconds());
        return ResponseEntity.status(HttpStatus.CREATED)
                .headers(privateHeaders())
                .body(toOwnedShareResponse(created));
    }

    @GetMapping("/threads/{threadId}/shares")
    public ResponseEntity<List<Map<String, Object>>> list(@PathVariable("threadId") String threadId) {
        String userId = AuthContext.requireCurrentUser().userId();
        List<Map<String, Object>> list = shareService.listOwned(threadId, userId).stream()
                .map(this::toOwnedShareResponse)
                .toList();
        return ResponseEntity.ok().headers(privateHeaders()).body(list);
    }

    @DeleteMapping("/threads/{threadId}/shares/{shareId}")
    public ResponseEntity<Void> revoke(
            @PathVariable("threadId") String threadId, @PathVariable("shareId") String shareId) {
        String userId = AuthContext.requireCurrentUser().userId();
        shareService.revoke(threadId, shareId, userId);
        return ResponseEntity.noContent().headers(privateHeaders()).build();
    }

    @SuppressWarnings("unchecked")
    @GetMapping("/shares/{shareToken}")
    public ResponseEntity<Map<String, Object>> readPublic(@PathVariable("shareToken") String shareToken) {
        ThreadShareRecord share = shareService.requireActiveByToken(shareToken);
        Map<String, Object> body = new LinkedHashMap<>();
        Map<String, Object> snapshot = JsonUtils.fromJson(share.snapshotJson(), Map.class);
        if (snapshot != null) {
            body.putAll(snapshot);
        }
        List<Object> artifacts = JsonUtils.fromJson(share.artifactsJson(), List.class);
        body.put("checkpoint_id", share.checkpointId());
        body.put("seq", share.seqNo());
        body.put(
                "created_at", share.createdAt() == null ? "" : share.createdAt().toString());
        body.put(
                "expires_at", share.expiresAt() == null ? "" : share.expiresAt().toString());
        body.put("artifacts", artifacts == null ? List.of() : artifacts);
        return ResponseEntity.ok().headers(privateHeaders()).body(body);
    }

    @GetMapping("/shares/{shareToken}/artifacts/**")
    public ResponseEntity<byte[]> readSharedArtifact(
            @PathVariable("shareToken") String shareToken,
            @RequestParam(name = "download", defaultValue = "false") boolean download,
            HttpServletRequest request) {
        String uri = request.getRequestURI();
        String prefix = "/api/shares/" + shareToken + "/artifacts/";
        int idx = uri.indexOf(prefix);
        String rawTail = idx < 0 ? "" : uri.substring(idx + prefix.length());
        String relPath;
        try {
            relPath = URLDecoder.decode(rawTail, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Malformed artifact path encoding", ex);
        }
        ArtifactService.ArtifactFile file = shareService.readSharedArtifact(shareToken, relPath);
        boolean forceDownload = download || file.activeContent();
        String disposition = (forceDownload ? "attachment" : "inline")
                + "; filename*=UTF-8''"
                + URLEncoder.encode(file.filename(), StandardCharsets.UTF_8).replace("+", "%20");
        HttpHeaders headers = privateHeaders();
        headers.setContentType(MediaType.parseMediaType(file.mimeType()));
        headers.setContentLength(file.bytes().length);
        headers.set(HttpHeaders.CONTENT_DISPOSITION, disposition);
        if (!"application/pdf".equalsIgnoreCase(file.mimeType())) {
            headers.set("Content-Security-Policy", SANDBOX_CSP);
        }
        return new ResponseEntity<>(file.bytes(), headers, HttpStatus.OK);
    }

    @PostMapping("/shares/{shareToken}/fork")
    public ResponseEntity<Map<String, Object>> fork(
            @PathVariable("shareToken") String shareToken, @RequestBody(required = false) Map<String, Object> body) {
        String userId = AuthContext.requireCurrentUser().userId();
        ThreadMetaRecord forked = shareService.forkShare(shareToken, userId);
        Map<String, Object> result = Map.of(
                "thread_id", forked.threadId(),
                "title", forked.title(),
                "created_at",
                        forked.createdAt() == null ? "" : forked.createdAt().toString());
        return ResponseEntity.ok().headers(privateHeaders()).body(result);
    }

    private Map<String, Object> toOwnedShareResponse(ThreadShareRecord r) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", r.id());
        map.put("share_token", r.shareToken());
        map.put("thread_id", r.threadId());
        map.put("checkpoint_id", r.checkpointId());
        map.put("seq", r.seqNo());
        map.put("created_at", r.createdAt() == null ? "" : r.createdAt().toString());
        map.put("expires_at", r.expiresAt() == null ? "" : r.expiresAt().toString());
        return map;
    }

    private HttpHeaders privateHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Cache-Control", "no-store");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("X-Robots-Tag", "noindex, nofollow");
        headers.set("X-Content-Type-Options", "nosniff");
        return headers;
    }

    public record ShareCreateRequest(
            @JsonProperty("checkpoint_id") String checkpointId,
            @JsonProperty("expires_in_seconds") Integer expiresInSeconds) {}
}
