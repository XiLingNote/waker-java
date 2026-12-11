package com.waker.runtime.skills;

import java.util.List;

/**
 * Full skill instruction document loaded on demand via progressive disclosure tools.
 */
public record SkillDocument(SkillMetadata metadata, String bodyMarkdown, List<String> auxiliaryFiles) {

    public SkillDocument {
        bodyMarkdown = bodyMarkdown == null ? "" : bodyMarkdown;
        auxiliaryFiles = auxiliaryFiles == null ? List.of() : List.copyOf(auxiliaryFiles);
    }
}
