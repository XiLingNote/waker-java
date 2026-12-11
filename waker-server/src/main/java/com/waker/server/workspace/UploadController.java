package com.waker.server.workspace;

import com.waker.server.auth.AuthContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * REST endpoints for thread file uploads ({@code /api/threads/{threadId}/uploads}).
 */
@RestController
@RequestMapping("/api/threads/{threadId}/uploads")
public final class UploadController {

    private final UploadService uploadService;

    public UploadController(UploadService uploadService) {
        this.uploadService = Objects.requireNonNull(uploadService, "uploadService must not be null");
    }

    @GetMapping("/limits")
    public Map<String, Object> limits(@PathVariable("threadId") String threadId) {
        AuthContext.requireCurrentUser();
        return uploadService.limits();
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> upload(
            @PathVariable("threadId") String threadId,
            @RequestParam(name = "files", required = false) List<MultipartFile> files,
            @RequestParam(name = "file", required = false) MultipartFile singleFile) {
        String userId = AuthContext.requireCurrentUser().userId();
        List<MultipartFile> all = new ArrayList<>();
        if (files != null) {
            all.addAll(files);
        }
        if (singleFile != null) {
            all.add(singleFile);
        }
        UploadService.UploadBatchResult result = uploadService.upload(threadId, userId, all);
        return Map.of(
                "success", result.success(),
                "files", result.files(),
                "message", result.message(),
                "skipped_files", result.skippedFiles());
    }

    @GetMapping("/list")
    public Map<String, Object> list(@PathVariable("threadId") String threadId) {
        String userId = AuthContext.requireCurrentUser().userId();
        List<Map<String, Object>> files = uploadService.list(threadId, userId);
        return Map.of("files", files, "count", files.size());
    }

    @DeleteMapping("/{filename:.+}")
    public Map<String, Object> delete(
            @PathVariable("threadId") String threadId, @PathVariable("filename") String filename) {
        String userId = AuthContext.requireCurrentUser().userId();
        uploadService.delete(threadId, userId, filename);
        return Map.of("success", true, "message", "Deleted " + filename);
    }
}
