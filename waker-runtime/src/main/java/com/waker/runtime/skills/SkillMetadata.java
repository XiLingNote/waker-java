package com.waker.runtime.skills;

import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lightweight skill metadata summary injected during progressive discovery (without full body content).
 */
public record SkillMetadata(
        String name,
        String description,
        String license,
        String category,
        String version,
        List<String> tags,
        Path skillFile,
        String source,
        boolean enabled,
        Map<String, Object> extraMetadata) {

    public SkillMetadata(
            String name,
            String description,
            String license,
            String category,
            String version,
            List<String> tags,
            Path skillFile) {
        this(name, description, license, category, version, tags, skillFile, "local", true, Map.of());
    }

    public SkillMetadata {
        name = name == null ? "" : name.trim();
        description = description == null ? "" : description.trim();
        license = license == null ? "" : license.trim();
        category = (category == null || category.isBlank()) ? "general" : category.trim();
        version = (version == null || version.isBlank()) ? "1.0.0" : version.trim();
        tags = tags == null ? List.of() : List.copyOf(tags);
        source = (source == null || source.isBlank()) ? "local" : source.trim();
        extraMetadata = extraMetadata == null || extraMetadata.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(extraMetadata));
    }

    public Path skillDir() {
        return skillFile == null ? null : skillFile.getParent();
    }

    public SkillMetadata withSourceAndEnabled(String newSource, boolean newEnabled) {
        return new SkillMetadata(
                name, description, license, category, version, tags, skillFile, newSource, newEnabled, extraMetadata);
    }
}
