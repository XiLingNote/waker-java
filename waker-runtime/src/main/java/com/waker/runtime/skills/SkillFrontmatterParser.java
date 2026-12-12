package com.waker.runtime.skills;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses {@code SKILL.md} YAML frontmatter and Markdown body, supporting both lenient discovery
 * parsing and strict validation prior to skill installation or mutation.
 */
public final class SkillFrontmatterParser {

    private static final Pattern VALID_SKILL_NAME = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$");
    private static final Pattern BLOCK_SCALAR_INDICATOR = Pattern.compile("^([|>])[+-]?\\d?[+-]?$");
    private static final Set<String> CORE_KEYS =
            Set.of("name", "description", "license", "category", "version", "enabled", "tags");

    private SkillFrontmatterParser() {}

    public record ParsedSkill(SkillMetadata metadata, String bodyMarkdown) {}

    public static ParsedSkill parse(String rawMarkdown, Path skillFile) {
        return parseInternal(rawMarkdown, skillFile, false);
    }

    /**
     * Strictly validate {@code SKILL.md} frontmatter and content prior to installation/publication.
     */
    public static ParsedSkill parseStrict(String rawMarkdown, Path skillFile) {
        return parseInternal(rawMarkdown, skillFile, true);
    }

    public static String validateSkillName(String skillName) {
        if (skillName == null || skillName.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Skill name must not be blank");
        }
        String trimmed = skillName.trim();
        if (trimmed.contains("..") || trimmed.contains("/") || trimmed.contains("\\") || trimmed.indexOf('\0') >= 0) {
            throw new WakerException(ErrorCode.PATH_TRAVERSAL_DENIED, "Unsafe skill name rejected: " + skillName);
        }
        if (!VALID_SKILL_NAME.matcher(trimmed).matches()) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "Skill name must match " + VALID_SKILL_NAME.pattern() + ", got: " + skillName);
        }
        return trimmed;
    }

    private static ParsedSkill parseInternal(String rawMarkdown, Path skillFile, boolean strict) {
        if (rawMarkdown == null || rawMarkdown.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "SKILL.md content must not be blank");
        }
        String normalized = rawMarkdown.replace("\r\n", "\n");
        if (normalized.startsWith("\uFEFF")) {
            normalized = normalized.substring(1);
        }

        Map<String, String> fields = new LinkedHashMap<>();
        List<String> tags = new ArrayList<>();
        String body = normalized.trim();
        boolean hasValidFrontmatter = false;

        if (normalized.startsWith("---\n") || "---".equals(normalized.trim())) {
            int closing = findClosingDelimiter(normalized);
            if (closing < 0) {
                if (strict) {
                    throw new WakerException(
                            ErrorCode.INVALID_ARGUMENT, "SKILL.md frontmatter is missing closing '---' delimiter");
                }
            } else {
                hasValidFrontmatter = true;
                String frontmatter = normalized.substring(4, closing);
                int bodyStart = closing + 4;
                if (bodyStart < normalized.length() && normalized.charAt(bodyStart) == '\n') {
                    bodyStart++;
                }
                body = normalized.substring(bodyStart).trim();
                parseFrontmatterBlock(frontmatter, fields, tags);
            }
        }

        if (strict && !hasValidFrontmatter) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT, "SKILL.md must begin with a valid YAML frontmatter block ('---')");
        }

        String rawName = unquote(fields.get("name"));
        if ((rawName == null || rawName.isBlank()) && skillFile != null && skillFile.getParent() != null) {
            Path parentFileName = skillFile.getParent().getFileName();
            rawName = parentFileName == null ? "" : parentFileName.toString();
        }

        if (strict) {
            if (rawName == null || rawName.isBlank()) {
                throw new WakerException(ErrorCode.INVALID_ARGUMENT, "SKILL.md frontmatter must declare 'name'");
            }
            rawName = validateSkillName(rawName);
        } else if (rawName == null || rawName.isBlank()) {
            rawName = "unnamed-skill";
        } else {
            validateSkillName(rawName);
        }

        String description = unquote(fields.getOrDefault("description", ""));
        String license = unquote(fields.getOrDefault("license", ""));
        String category = unquote(fields.getOrDefault("category", "general"));
        String version = unquote(fields.getOrDefault("version", "1.0.0"));
        boolean enabled = parseBooleanOrDefault(fields.get("enabled"), true);

        if (strict && description.isBlank() && body.isBlank()) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "SKILL.md must contain either a non-blank 'description' or Markdown instructions");
        }

        Map<String, Object> extra = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : fields.entrySet()) {
            if (!CORE_KEYS.contains(entry.getKey())) {
                extra.put(entry.getKey(), unquote(entry.getValue()));
            }
        }

        SkillMetadata metadata = new SkillMetadata(
                rawName,
                description,
                license,
                category,
                version,
                tags,
                skillFile,
                "local",
                enabled,
                Collections.unmodifiableMap(extra));
        return new ParsedSkill(metadata, body);
    }

    private static int findClosingDelimiter(String normalized) {
        int pos = 4;
        while (pos <= normalized.length()) {
            int nextNewline = normalized.indexOf('\n', pos);
            String line = nextNewline < 0 ? normalized.substring(pos) : normalized.substring(pos, nextNewline);
            if ("---".equals(line.trim())) {
                return pos - 1;
            }
            if (nextNewline < 0) {
                break;
            }
            pos = nextNewline + 1;
        }
        return -1;
    }

    private static void parseFrontmatterBlock(String block, Map<String, String> fields, List<String> tags) {
        String[] lines = block.split("\n", -1);
        String currentListKey = null;
        int i = 0;
        while (i < lines.length) {
            String line = lines[i];
            String trimmed = line.trim();
            i++;
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            if (trimmed.startsWith("- ") && "tags".equals(currentListKey)) {
                String item = unquote(trimmed.substring(2).trim());
                if (!item.isEmpty()) {
                    tags.add(item);
                }
                continue;
            }
            int colon = trimmed.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String key = trimmed.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String val = trimmed.substring(colon + 1).trim();
            if ("tags".equals(key)) {
                currentListKey = "tags";
                if (val.startsWith("[") && val.endsWith("]")) {
                    String inner = val.substring(1, val.length() - 1);
                    for (String part : inner.split(",")) {
                        String item = unquote(part.trim());
                        if (!item.isEmpty()) {
                            tags.add(item);
                        }
                    }
                    currentListKey = null;
                } else if (!val.isEmpty()) {
                    for (String part : val.split(",")) {
                        String item = unquote(part.trim());
                        if (!item.isEmpty()) {
                            tags.add(item);
                        }
                    }
                    currentListKey = null;
                }
                continue;
            }
            currentListKey = null;
            boolean topLevel = !Character.isWhitespace(line.charAt(0));
            if (topLevel) {
                Matcher blockScalar = BLOCK_SCALAR_INDICATOR.matcher(val);
                if (blockScalar.matches()) {
                    // YAML block scalar: "|" keeps newlines (literal), ">" folds lines into spaces.
                    List<String> blockLines = new ArrayList<>();
                    while (i < lines.length && isIndentedOrBlank(lines[i])) {
                        blockLines.add(lines[i]);
                        i++;
                    }
                    fields.put(key, renderBlockScalar(blockLines, "|".equals(blockScalar.group(1))));
                    continue;
                }
                if (!val.isEmpty()) {
                    // Plain or quoted multi-line scalar: indented continuation lines fold into spaces.
                    StringBuilder folded = new StringBuilder(val);
                    while (i < lines.length && !lines[i].trim().isEmpty() && isIndentedOrBlank(lines[i])) {
                        folded.append(' ').append(lines[i].trim());
                        i++;
                    }
                    val = folded.toString();
                }
            }
            fields.put(key, val);
        }
    }

    private static boolean isIndentedOrBlank(String line) {
        return line.trim().isEmpty() || Character.isWhitespace(line.charAt(0));
    }

    private static String renderBlockScalar(List<String> blockLines, boolean literal) {
        int indent = Integer.MAX_VALUE;
        for (String l : blockLines) {
            if (!l.trim().isEmpty()) {
                int n = 0;
                while (n < l.length() && Character.isWhitespace(l.charAt(n))) {
                    n++;
                }
                indent = Math.min(indent, n);
            }
        }
        if (indent == Integer.MAX_VALUE) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        boolean previousBlank = true;
        for (String l : blockLines) {
            if (l.trim().isEmpty()) {
                out.append('\n');
                previousBlank = true;
                continue;
            }
            String content = l.length() > indent ? l.substring(indent) : l.trim();
            if (literal) {
                out.append(content).append('\n');
            } else {
                if (!previousBlank) {
                    out.append(' ');
                }
                out.append(content.trim());
                previousBlank = false;
            }
        }
        return out.toString().strip();
    }

    private static boolean parseBooleanOrDefault(String raw, boolean defaultValue) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        String normalized = unquote(raw).trim().toLowerCase(Locale.ROOT);
        if ("false".equals(normalized) || "no".equals(normalized) || "0".equals(normalized)) {
            return false;
        }
        if ("true".equals(normalized) || "yes".equals(normalized) || "1".equals(normalized)) {
            return true;
        }
        return defaultValue;
    }

    private static String unquote(String value) {
        if (value == null) {
            return "";
        }
        String s = value.trim();
        if (s.length() >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")))) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }
}
