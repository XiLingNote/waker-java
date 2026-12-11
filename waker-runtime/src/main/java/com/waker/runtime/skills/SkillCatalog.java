package com.waker.runtime.skills;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.skill.SkillBox;
import io.agentscope.core.skill.repository.AgentSkillRepository;
import io.agentscope.core.skill.repository.AgentSkillRepositoryInfo;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Progressive-disclosure multi-root Markdown skills catalog.
 *
 * <p>Discovery indexes only lightweight {@link SkillMetadata} summaries ({@code name}, {@code
 * description}, {@code tags}, {@code category}, {@code version}, {@code enabled}) into an
 * immutable atomic snapshot guarded by {@link ReentrantLock} (no {@code synchronized}). Full {@code
 * SKILL.md} instructions and auxiliary files inside the skill directory are loaded strictly on
 * demand with full path-traversal and symlink-escape protection.
 */
public final class SkillCatalog {

    private static final Logger log = LoggerFactory.getLogger(SkillCatalog.class);
    public static final String SKILL_FILENAME = "SKILL.md";
    public static final String DISABLED_MARKER = ".disabled";
    public static final long MAX_AUX_FILE_BYTES = 2L * 1024 * 1024;

    public record SkillRoot(String source, Path directory) {
        public SkillRoot {
            source = (source == null || source.isBlank()) ? "local" : source.trim();
        }
    }

    public record ScoredSkill(SkillMetadata metadata, double score) {}

    private final List<SkillRoot> skillRoots;
    private final ReentrantLock reloadLock = new ReentrantLock();
    private volatile Map<String, SkillMetadata> indexSnapshot = Map.of();

    public SkillCatalog(List<Path> skillRoots) {
        this(toDefaultRoots(skillRoots), true);
    }

    public static SkillCatalog fromRoots(List<SkillRoot> roots) {
        return new SkillCatalog(roots, true);
    }

    public static SkillCatalog empty() {
        return new SkillCatalog(List.of(), false);
    }

    private SkillCatalog(List<SkillRoot> skillRoots, boolean loadImmediately) {
        this.skillRoots = skillRoots == null ? List.of() : List.copyOf(skillRoots);
        if (loadImmediately) {
            reload();
        }
    }

    private static List<SkillRoot> toDefaultRoots(List<Path> paths) {
        if (paths == null || paths.isEmpty()) {
            return List.of();
        }
        List<SkillRoot> roots = new ArrayList<>(paths.size());
        for (int i = 0; i < paths.size(); i++) {
            Path p = paths.get(i);
            if (p != null) {
                roots.add(new SkillRoot("root-" + i, p));
            }
        }
        return roots;
    }

    /**
     * Rescan all configured skill roots in priority order (later roots override earlier roots on
     * name conflict) and atomically replace the metadata index snapshot.
     */
    public void reload() {
        reloadLock.lock();
        try {
            Map<String, SkillMetadata> nextIndex = new LinkedHashMap<>();
            for (SkillRoot root : skillRoots) {
                Path dir = root.directory();
                if (dir == null || !Files.isDirectory(dir)) {
                    continue;
                }
                Path normalizedRoot = dir.toAbsolutePath().normalize();
                try (Stream<Path> walk = Files.walk(normalizedRoot, 3)) {
                    List<Path> skillFiles = walk.filter(Files::isRegularFile)
                            .filter(p -> SKILL_FILENAME.equals(p.getFileName().toString()))
                            .filter(p -> !isInsideHiddenWorkDir(normalizedRoot, p))
                            .sorted()
                            .toList();
                    for (Path skillFile : skillFiles) {
                        indexSkillFile(root.source(), normalizedRoot, skillFile, nextIndex);
                    }
                } catch (IOException ex) {
                    log.warn("Failed to scan skill root {} ({}): {}", root.source(), dir, ex.getMessage());
                }
            }
            this.indexSnapshot = Collections.unmodifiableMap(nextIndex);
        } finally {
            reloadLock.unlock();
        }
    }

    public List<SkillMetadata> listAll() {
        return indexSnapshot.values().stream()
                .sorted(Comparator.comparing(SkillMetadata::name, String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    public List<SkillMetadata> listEnabled() {
        return listEnabled(null);
    }

    public List<SkillMetadata> listEnabled(Collection<String> allowedSkillNames) {
        Set<String> filter = normalizeFilter(allowedSkillNames);
        return indexSnapshot.values().stream()
                .filter(SkillMetadata::enabled)
                .filter(meta -> filter == null || filter.contains(meta.name().toLowerCase(Locale.ROOT)))
                .sorted(Comparator.comparing(SkillMetadata::name, String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    public Optional<SkillMetadata> findMetadata(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(indexSnapshot.get(name.trim()));
    }

    /**
     * Build a lightweight System Prompt index containing only skill metadata summaries
     * ({@code name}, {@code category}, {@code description}, {@code tags}) without full bodies.
     */
    public String buildPromptIndex() {
        return buildPromptIndex(null);
    }

    public String buildPromptIndex(Collection<String> allowedSkillNames) {
        List<SkillMetadata> skills = listEnabled(allowedSkillNames);
        if (skills.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("Available Skills (call describe_skill(skillName) to load full instructions, ")
                .append("or read_skill_file(skillName, relativePath) to inspect auxiliary resources):\n");
        for (SkillMetadata skill : skills) {
            sb.append("- ").append(skill.name());
            if (!skill.category().isBlank()) {
                sb.append(" [category=").append(skill.category()).append(']');
            }
            if (!skill.tags().isEmpty()) {
                sb.append(" [tags=").append(String.join(", ", skill.tags())).append(']');
            }
            sb.append(": ").append(skill.description()).append('\n');
        }
        return sb.toString();
    }

    public SkillDocument describeSkill(String name) {
        return describeSkill(name, false);
    }

    /**
     * Load the full {@code SKILL.md} body and safe auxiliary file listing on demand.
     */
    public SkillDocument describeSkill(String name, boolean includeDisabled) {
        SkillMetadata meta = requireAccessibleMetadata(name, includeDisabled);
        try {
            String raw = Files.readString(meta.skillFile(), StandardCharsets.UTF_8);
            SkillFrontmatterParser.ParsedSkill parsed = SkillFrontmatterParser.parse(raw, meta.skillFile());
            SkillMetadata refreshedMeta = parsed.metadata().withSourceAndEnabled(meta.source(), meta.enabled());
            List<String> aux = listAuxiliaryFiles(meta.skillDir());
            return new SkillDocument(refreshedMeta, parsed.bodyMarkdown(), aux);
        } catch (IOException ex) {
            throw new WakerException(ErrorCode.STORAGE_ERROR, "Failed to read SKILL.md for skill " + name, ex);
        }
    }

    public String readAuxiliaryFile(String skillName, String relativePath) {
        return readAuxiliaryFile(skillName, relativePath, false);
    }

    /**
     * Read an auxiliary file from within a skill's root directory while strictly rejecting path
     * traversal, absolute paths, hidden marker files, and symlink escapes.
     */
    public String readAuxiliaryFile(String skillName, String relativePath, boolean includeDisabled) {
        SkillMetadata meta = requireAccessibleMetadata(skillName, includeDisabled);
        Path skillDir = meta.skillDir();
        if (skillDir == null || !Files.isDirectory(skillDir)) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Skill directory not found for: " + skillName);
        }

        Path resolved = resolveSafeSkillFile(skillDir, relativePath);
        if (!Files.exists(resolved) || !Files.isRegularFile(resolved)) {
            throw new WakerException(
                    ErrorCode.NOT_FOUND, "Auxiliary file not found in skill '" + meta.name() + "': " + relativePath);
        }

        try {
            long size = Files.size(resolved);
            if (size > MAX_AUX_FILE_BYTES) {
                throw new WakerException(
                        ErrorCode.INVALID_ARGUMENT,
                        "Auxiliary file exceeds maximum readable size (" + MAX_AUX_FILE_BYTES + " bytes): "
                                + relativePath);
            }
            return Files.readString(resolved, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new WakerException(
                    ErrorCode.STORAGE_ERROR,
                    "Failed to read auxiliary file '" + relativePath + "' for skill " + meta.name(),
                    ex);
        }
    }

    public List<ScoredSkill> searchByIntent(String query, int topK) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        String[] tokens = query.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}_-]+");
        List<ScoredSkill> scored = new ArrayList<>();
        for (SkillMetadata meta : indexSnapshot.values()) {
            if (!meta.enabled()) {
                continue;
            }
            double score = computeIntentScore(meta, tokens);
            if (score > 0.0) {
                scored.add(new ScoredSkill(meta, score));
            }
        }
        scored.sort(Comparator.comparingDouble(ScoredSkill::score).reversed());
        int limit = topK <= 0 ? 5 : topK;
        return scored.stream().limit(limit).toList();
    }

    /**
     * Convert an enabled skill into an AgentScope {@link AgentSkill}.
     */
    public AgentSkill toAgentSkill(String skillName) {
        SkillDocument doc = describeSkill(skillName, false);
        SkillMetadata meta = doc.metadata();
        Map<String, String> resources = new LinkedHashMap<>();
        for (String relPath : doc.auxiliaryFiles()) {
            try {
                Path safeFile = resolveSafeSkillFile(meta.skillDir(), relPath);
                if (Files.isRegularFile(safeFile) && Files.size(safeFile) <= MAX_AUX_FILE_BYTES) {
                    resources.put(relPath, Files.readString(safeFile, StandardCharsets.UTF_8));
                }
            } catch (Exception ex) {
                log.debug(
                        "Skipping non-text or restricted skill resource {}/{}: {}",
                        meta.name(),
                        relPath,
                        ex.getMessage());
            }
        }
        Map<String, Object> asMeta = new LinkedHashMap<>(meta.extraMetadata());
        asMeta.put("name", meta.name());
        asMeta.put("description", meta.description());
        asMeta.put("category", meta.category());
        asMeta.put("version", meta.version());
        if (!meta.license().isBlank()) {
            asMeta.put("license", meta.license());
        }
        if (!meta.tags().isEmpty()) {
            asMeta.put("tags", meta.tags());
        }
        return AgentSkill.builder()
                .name(meta.name())
                .description(meta.description())
                .metadata(asMeta)
                .skillContent(doc.bodyMarkdown())
                .resources(resources)
                .source(meta.source())
                .originDir(meta.skillDir())
                .build();
    }

    public List<AgentSkill> toAgentSkills(Collection<String> allowedSkillNames) {
        return listEnabled(allowedSkillNames).stream()
                .map(meta -> toAgentSkill(meta.name()))
                .toList();
    }

    public void populateSkillBox(SkillBox skillBox, Collection<String> allowedSkillNames) {
        Objects.requireNonNull(skillBox, "skillBox must not be null");
        for (AgentSkill agentSkill : toAgentSkills(allowedSkillNames)) {
            skillBox.registerSkill(agentSkill);
        }
    }

    /**
     * Expose a read-only AgentScope {@link AgentSkillRepository} view backed by this catalog,
     * optionally scoped to {@code allowedSkillNames}.
     */
    public AgentSkillRepository asAgentSkillRepository(Collection<String> allowedSkillNames) {
        Set<String> filter = normalizeFilter(allowedSkillNames);
        return new CatalogAgentSkillRepository(this, filter);
    }

    /**
     * Create an AgentScope tool object providing {@code describe_skill} and {@code read_skill_file}
     * restricted to {@code allowedSkillNames}.
     */
    public ProgressiveSkillTools progressiveTools(Collection<String> allowedSkillNames) {
        return new ProgressiveSkillTools(this, allowedSkillNames);
    }

    public List<SkillRoot> skillRoots() {
        return skillRoots;
    }

    private SkillMetadata requireAccessibleMetadata(String name, boolean includeDisabled) {
        if (name == null || name.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Skill name must not be blank");
        }
        SkillMetadata meta = indexSnapshot.get(name.trim());
        if (meta == null) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Skill not found: " + name);
        }
        if (!includeDisabled && !meta.enabled()) {
            throw new WakerException(ErrorCode.FORBIDDEN, "Skill is disabled: " + meta.name());
        }
        return meta;
    }

    private void indexSkillFile(String source, Path rootDir, Path skillFile, Map<String, SkillMetadata> nextIndex) {
        try {
            Path skillDir = skillFile.getParent();
            if (skillDir == null || Files.isSymbolicLink(skillFile) || hasSymlinkAncestor(rootDir, skillFile)) {
                log.warn("Skipping symlinked skill file outside safe root: {}", skillFile);
                return;
            }
            String raw = Files.readString(skillFile, StandardCharsets.UTF_8);
            SkillFrontmatterParser.ParsedSkill parsed = SkillFrontmatterParser.parse(raw, skillFile);
            boolean disabledByMarker = Files.exists(skillDir.resolve(DISABLED_MARKER));
            boolean effectiveEnabled = parsed.metadata().enabled() && !disabledByMarker;
            SkillMetadata enriched = parsed.metadata().withSourceAndEnabled(source, effectiveEnabled);
            nextIndex.put(enriched.name(), enriched);
        } catch (Exception ex) {
            log.warn("Skipping invalid skill file {}: {}", skillFile, ex.getMessage());
        }
    }

    private List<String> listAuxiliaryFiles(Path skillDir) throws IOException {
        if (skillDir == null || !Files.isDirectory(skillDir)) {
            return List.of();
        }
        Path normalizedRoot = skillDir.toAbsolutePath().normalize();
        try (Stream<Path> walk = Files.walk(normalizedRoot, 4)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> !Files.isSymbolicLink(p) && !hasSymlinkAncestor(normalizedRoot, p))
                    .map(normalizedRoot::relativize)
                    .map(p -> p.toString().replace('\\', '/'))
                    .filter(rel -> !SKILL_FILENAME.equals(rel) && !DISABLED_MARKER.equals(rel))
                    .sorted()
                    .toList();
        }
    }

    static Path resolveSafeSkillFile(Path skillDir, String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Auxiliary file path must not be blank");
        }
        String raw = relativePath.trim();
        if (raw.indexOf('\0') >= 0
                || raw.startsWith("/")
                || raw.startsWith("\\")
                || (raw.length() >= 2 && Character.isLetter(raw.charAt(0)) && raw.charAt(1) == ':')) {
            throw new WakerException(
                    ErrorCode.PATH_TRAVERSAL_DENIED, "Absolute or invalid skill file path rejected: " + relativePath);
        }

        String normalizedSeparators = raw.replace('\\', '/');
        String[] segments = normalizedSeparators.split("/");
        for (String seg : segments) {
            if ("..".equals(seg)) {
                throw new WakerException(
                        ErrorCode.PATH_TRAVERSAL_DENIED,
                        "Path traversal segment '..' rejected in skill file path: " + relativePath);
            }
        }
        if (DISABLED_MARKER.equals(normalizedSeparators) || SKILL_FILENAME.equals(normalizedSeparators)) {
            if (DISABLED_MARKER.equals(normalizedSeparators)) {
                throw new WakerException(
                        ErrorCode.PATH_TRAVERSAL_DENIED, "Access to internal marker file denied: " + relativePath);
            }
        }

        Path normalizedSkillDir = skillDir.toAbsolutePath().normalize();
        Path resolved = normalizedSkillDir.resolve(normalizedSeparators).normalize();
        if (!resolved.startsWith(normalizedSkillDir) || resolved.equals(normalizedSkillDir)) {
            throw new WakerException(
                    ErrorCode.PATH_TRAVERSAL_DENIED, "Skill file path escapes skill directory: " + relativePath);
        }
        if (Files.isSymbolicLink(resolved) || hasSymlinkAncestor(normalizedSkillDir, resolved)) {
            throw new WakerException(
                    ErrorCode.PATH_TRAVERSAL_DENIED, "Symlink escape rejected in skill file path: " + relativePath);
        }
        if (Files.exists(resolved)) {
            try {
                Path realRoot = normalizedSkillDir.toRealPath();
                Path realTarget = resolved.toRealPath();
                if (!realTarget.startsWith(realRoot)) {
                    throw new WakerException(
                            ErrorCode.PATH_TRAVERSAL_DENIED,
                            "Resolved real path escapes skill directory: " + relativePath);
                }
            } catch (IOException ex) {
                throw new WakerException(
                        ErrorCode.PATH_TRAVERSAL_DENIED,
                        "Failed to verify real path for skill file: " + relativePath,
                        ex);
            }
        }
        return resolved;
    }

    private static boolean hasSymlinkAncestor(Path rootDir, Path target) {
        Path current = target;
        while (current != null && !current.equals(rootDir)) {
            if (Files.isSymbolicLink(current)) {
                return true;
            }
            current = current.getParent();
        }
        return false;
    }

    private static boolean isInsideHiddenWorkDir(Path rootDir, Path candidate) {
        Path relative = rootDir.relativize(candidate);
        for (Path part : relative) {
            String segment = part.toString();
            if (segment.startsWith(".waker-skill-")) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> normalizeFilter(Collection<String> allowedSkillNames) {
        if (allowedSkillNames == null) {
            return null;
        }
        return allowedSkillNames.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(s -> s.toLowerCase(Locale.ROOT))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private static double computeIntentScore(SkillMetadata meta, String[] tokens) {
        String nameLower = Objects.toString(meta.name(), "").toLowerCase(Locale.ROOT);
        String descLower = Objects.toString(meta.description(), "").toLowerCase(Locale.ROOT);
        String categoryLower = Objects.toString(meta.category(), "").toLowerCase(Locale.ROOT);
        List<String> tagsLower =
                meta.tags().stream().map(t -> t.toLowerCase(Locale.ROOT)).toList();
        double score = 0.0;
        for (String token : tokens) {
            if (token.length() < 2) {
                continue;
            }
            if (nameLower.contains(token)) {
                score += 3.0;
            }
            if (tagsLower.stream().anyMatch(t -> t.contains(token))) {
                score += 2.0;
            }
            if (categoryLower.contains(token)) {
                score += 1.5;
            }
            if (descLower.contains(token)) {
                score += 1.0;
            }
        }
        return score;
    }

    /**
     * Progressive-disclosure toolset registered into an employee's {@link io.agentscope.core.tool.Toolkit}
     * to read full {@code SKILL.md} instructions and auxiliary files only for authorized skills.
     */
    public static final class ProgressiveSkillTools {

        private final SkillCatalog catalog;
        private final Set<String> allowedSkillNames;

        public ProgressiveSkillTools(SkillCatalog catalog, Collection<String> allowedSkillNames) {
            this.catalog = Objects.requireNonNull(catalog, "catalog must not be null");
            this.allowedSkillNames = normalizeFilter(allowedSkillNames);
        }

        @Tool(
                name = "describe_skill",
                description =
                        "Load the full SKILL.md instructions and list of auxiliary files for an authorized skill.",
                readOnly = true,
                concurrencySafe = true)
        public String describeSkillTool(
                @ToolParam(name = "skillName", required = true, description = "Exact skill name to load")
                        String skillName) {
            String normalized = requireAuthorizedSkill(skillName);
            SkillDocument doc = catalog.describeSkill(normalized);
            StringBuilder sb = new StringBuilder();
            sb.append("# Skill: ").append(doc.metadata().name()).append('\n');
            if (!doc.metadata().description().isBlank()) {
                sb.append("Description: ").append(doc.metadata().description()).append('\n');
            }
            if (!doc.auxiliaryFiles().isEmpty()) {
                sb.append("Auxiliary Files: ")
                        .append(String.join(", ", doc.auxiliaryFiles()))
                        .append('\n');
            }
            sb.append("\n").append(doc.bodyMarkdown());
            return sb.toString();
        }

        @Tool(
                name = "read_skill_file",
                description =
                        "Read an auxiliary resource file (e.g. references/guide.md) inside an authorized skill directory.",
                readOnly = true,
                concurrencySafe = true)
        public String readSkillFileTool(
                @ToolParam(name = "skillName", required = true, description = "Exact skill name") String skillName,
                @ToolParam(
                                name = "relativePath",
                                required = true,
                                description = "Relative path inside the skill directory")
                        String relativePath) {
            String normalized = requireAuthorizedSkill(skillName);
            return catalog.readAuxiliaryFile(normalized, relativePath);
        }

        private String requireAuthorizedSkill(String skillName) {
            if (skillName == null || skillName.isBlank()) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, "skillName must not be blank");
            }
            String trimmed = skillName.trim();
            if (allowedSkillNames != null && !allowedSkillNames.contains(trimmed.toLowerCase(Locale.ROOT))) {
                throw new WakerException(ErrorCode.FORBIDDEN, "Skill is not authorized for this employee: " + trimmed);
            }
            return trimmed;
        }
    }

    private static final class CatalogAgentSkillRepository implements AgentSkillRepository {

        private final SkillCatalog catalog;
        private final Set<String> allowedSkillNames;

        private CatalogAgentSkillRepository(SkillCatalog catalog, Set<String> allowedSkillNames) {
            this.catalog = catalog;
            this.allowedSkillNames = allowedSkillNames;
        }

        @Override
        public AgentSkill getSkill(String name) {
            if (name == null || name.isBlank()) {
                return null;
            }
            String trimmed = name.trim();
            if (allowedSkillNames != null && !allowedSkillNames.contains(trimmed.toLowerCase(Locale.ROOT))) {
                return null;
            }
            Optional<SkillMetadata> meta = catalog.findMetadata(trimmed);
            if (meta.isEmpty() || !meta.get().enabled()) {
                return null;
            }
            return catalog.toAgentSkill(trimmed);
        }

        @Override
        public List<String> getAllSkillNames() {
            return catalog.listEnabled(allowedSkillNames).stream()
                    .map(SkillMetadata::name)
                    .toList();
        }

        @Override
        public List<AgentSkill> getAllSkills() {
            return catalog.toAgentSkills(allowedSkillNames);
        }

        @Override
        public boolean save(List<AgentSkill> skills, boolean force) {
            return false;
        }

        @Override
        public boolean delete(String name) {
            return false;
        }

        @Override
        public boolean skillExists(String name) {
            if (name == null || name.isBlank()) {
                return false;
            }
            String trimmed = name.trim();
            if (allowedSkillNames != null && !allowedSkillNames.contains(trimmed.toLowerCase(Locale.ROOT))) {
                return false;
            }
            return catalog.findMetadata(trimmed).filter(SkillMetadata::enabled).isPresent();
        }

        @Override
        public AgentSkillRepositoryInfo getRepositoryInfo() {
            String location = catalog.skillRoots().stream()
                    .map(r -> r.directory().toString())
                    .collect(Collectors.joining(","));
            return new AgentSkillRepositoryInfo("waker-skill-catalog", location, false);
        }

        @Override
        public String getSource() {
            return "waker-skill-catalog";
        }

        @Override
        public void setWriteable(boolean writeable) {
            // Read-only catalog view
        }

        @Override
        public boolean isWriteable() {
            return false;
        }
    }
}
