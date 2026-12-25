package com.waker.server.tools;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.runtime.skills.SkillCatalog;
import com.waker.runtime.skills.SkillDocument;
import com.waker.runtime.skills.SkillMetadata;
import com.waker.runtime.skills.SkillMutationService;
import com.waker.server.auth.AuthContext;
import com.waker.server.auth.AuthenticatedUser;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * Exposes Markdown skills listing, intent search, on-demand full document retrieval,
 * reload, safe ZIP archive installation, enable/disable toggle, and uninstallation.
 */
@RestController
@RequestMapping("/api/skills")
public final class SkillsController {

    private final SkillCatalog skillCatalog;
    private final SkillMutationService skillMutationService;

    public SkillsController(SkillCatalog skillCatalog, SkillMutationService skillMutationService) {
        this.skillCatalog = Objects.requireNonNull(skillCatalog, "skillCatalog must not be null");
        this.skillMutationService =
                Objects.requireNonNull(skillMutationService, "skillMutationService must not be null");
    }

    @GetMapping
    public Map<String, Object> listSkills() {
        AuthContext.requireCurrent();
        List<Map<String, Object>> skills = skillCatalog.listAll().stream()
                .map(SkillsController::toMetadataMap)
                .toList();
        return Map.of("skills", skills, "total", skills.size());
    }

    @GetMapping("/search")
    public Map<String, Object> searchSkills(
            @RequestParam("q") String query, @RequestParam(value = "top_k", defaultValue = "5") int topK) {
        AuthContext.requireCurrent();
        List<Map<String, Object>> results = skillCatalog.searchByIntent(query, topK).stream()
                .map(scored ->
                        Map.<String, Object>of("metadata", toMetadataMap(scored.metadata()), "score", scored.score()))
                .toList();
        return Map.of("results", results);
    }

    @GetMapping("/diagnostics/custom")
    public Map<String, Object> customDiagnostics() {
        AuthContext.requireCurrent();
        return Map.of("diagnostics", List.of());
    }

    @PostMapping("/reload")
    public Map<String, Object> reloadSkills() {
        requireAdmin();
        skillCatalog.reload();
        return Map.of(
                "status",
                "ok",
                "scope",
                "process",
                "total",
                skillCatalog.listAll().size());
    }

    @GetMapping("/{name}")
    public Map<String, Object> describeSkill(
            @PathVariable("name") String name,
            @RequestParam(name = "include_disabled", defaultValue = "false") boolean includeDisabled) {
        AuthContext.requireCurrent();
        SkillDocument doc = skillCatalog.describeSkill(name, includeDisabled);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("metadata", toMetadataMap(doc.metadata()));
        body.put("body_markdown", doc.bodyMarkdown());
        body.put("auxiliary_files", doc.auxiliaryFiles());
        return body;
    }

    @PostMapping(value = "/install", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> installSkill(
            @RequestParam(name = "file", required = false) MultipartFile file,
            @RequestParam(name = "archive", required = false) MultipartFile archive,
            @RequestParam(name = "overwrite", defaultValue = "false") boolean overwrite) {
        requireAdmin();
        MultipartFile target = file != null ? file : archive;
        if (target == null || target.isEmpty()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Skill archive file must not be empty");
        }
        try {
            SkillMetadata installed =
                    skillMutationService.installArchive(target.getBytes(), target.getOriginalFilename(), overwrite);
            return ResponseEntity.status(HttpStatus.CREATED)
                    .body(Map.of("status", "installed", "name", installed.name(), "skill", toMetadataMap(installed)));
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to read uploaded skill archive", ex);
        }
    }

    @PostMapping("/{name}/enable")
    public Map<String, Object> enableSkill(@PathVariable("name") String name) {
        requireAdmin();
        skillMutationService.enableSkill(name);
        SkillMetadata meta = skillCatalog.findMetadata(name).orElse(null);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "enabled");
        body.put("name", name);
        body.put("enabled", true);
        if (meta != null) {
            body.put("skill", toMetadataMap(meta));
        }
        return body;
    }

    @PostMapping("/{name}/disable")
    public Map<String, Object> disableSkill(@PathVariable("name") String name) {
        requireAdmin();
        skillMutationService.disableSkill(name);
        SkillMetadata meta = skillCatalog.findMetadata(name).orElse(null);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "disabled");
        body.put("name", name);
        body.put("enabled", false);
        if (meta != null) {
            body.put("skill", toMetadataMap(meta));
        }
        return body;
    }

    @DeleteMapping("/{name}")
    public Map<String, Object> uninstallSkill(@PathVariable("name") String name) {
        requireAdmin();
        boolean removed = skillMutationService.uninstallSkill(name);
        if (!removed) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Skill not found: " + name);
        }
        return Map.of("status", "deleted", "name", name);
    }

    private static AuthenticatedUser requireAdmin() {
        AuthenticatedUser user = AuthContext.requireCurrent();
        if (!user.isAdmin()) {
            throw new WakerException(ErrorCode.FORBIDDEN, "Admin privileges required to modify global skills");
        }
        return user;
    }

    private static Map<String, Object> toMetadataMap(SkillMetadata meta) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("name", meta.name());
        map.put("description", meta.description());
        map.put("license", meta.license());
        map.put("category", meta.category());
        map.put("version", meta.version());
        map.put("tags", meta.tags());
        map.put("source", meta.source());
        map.put("enabled", meta.enabled());
        return map;
    }
}
