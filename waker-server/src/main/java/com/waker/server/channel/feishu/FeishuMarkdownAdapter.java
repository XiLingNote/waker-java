package com.waker.server.channel.feishu;

import com.waker.common.json.JsonUtils;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Adapts standard Markdown into Feishu interactive card ({@code interactive}) JSON payloads,
 * supporting title extraction, long-text chunking, and plain-text fallback.
 */
public final class FeishuMarkdownAdapter {

    public static final int DEFAULT_MAX_CHUNK_CHARS = 3500;
    public static final String DEFAULT_TITLE = "Waker";

    private static final Pattern LEADING_HEADING = Pattern.compile("^#{1,3}\\s+(.+?)\\s*$");
    private static final Pattern FENCED_CODE_MARKER = Pattern.compile("```\\w*\\n?");
    private static final Pattern MARKDOWN_LINK = Pattern.compile("\\[([^\\]]+)]\\(([^)]+)\\)");
    private static final Pattern MARKDOWN_EMPHASIS = Pattern.compile("(\\*\\*|__|\\*|_|~~|`)(.+?)\\1");
    private static final Pattern HEADING_PREFIX = Pattern.compile("(?m)^#{1,6}\\s+");

    private FeishuMarkdownAdapter() {}

    /**
     * Extracted card title and normalized markdown body.
     */
    public record TitleAndBody(String title, String body) {}

    /**
     * Extracts a card header title from the markdown when no explicit title is provided.
     * If the first non-blank line is a Markdown heading ({@code # .. ###}), it becomes the title
     * and is stripped from the body when additional body lines remain.
     */
    public static TitleAndBody extractTitleAndBody(String markdown, String fallbackTitle) {
        String normalized = normalizeLineEndings(markdown);
        String explicitTitle = fallbackTitle == null ? "" : fallbackTitle.trim();
        if (normalized.isBlank()) {
            return new TitleAndBody(explicitTitle.isEmpty() ? DEFAULT_TITLE : explicitTitle, "");
        }
        if (!explicitTitle.isEmpty()) {
            return new TitleAndBody(explicitTitle, normalized.trim());
        }

        String[] lines = normalized.split("\n", -1);
        int firstNonBlank = -1;
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].isBlank()) {
                firstNonBlank = i;
                break;
            }
        }
        if (firstNonBlank < 0) {
            return new TitleAndBody(DEFAULT_TITLE, "");
        }

        Matcher matcher = LEADING_HEADING.matcher(lines[firstNonBlank].trim());
        if (matcher.matches()) {
            String extracted = truncateTitle(matcher.group(1).trim());
            StringBuilder remainder = new StringBuilder();
            for (int i = firstNonBlank + 1; i < lines.length; i++) {
                if (!remainder.isEmpty()) {
                    remainder.append('\n');
                }
                remainder.append(lines[i]);
            }
            String body = remainder.toString().trim();
            if (body.isEmpty()) {
                return new TitleAndBody(extracted, matcher.group(1).trim());
            }
            return new TitleAndBody(extracted, body);
        }
        return new TitleAndBody(DEFAULT_TITLE, normalized.trim());
    }

    /**
     * Splits long Markdown text into bounded chunks, preferring paragraph/line boundaries.
     */
    public static List<String> splitChunks(String markdown, int maxChunkChars) {
        String normalized = normalizeLineEndings(markdown).trim();
        if (normalized.isEmpty()) {
            return List.of("");
        }
        int limit = Math.max(200, maxChunkChars);
        if (normalized.length() <= limit) {
            return List.of(normalized);
        }

        List<String> chunks = new ArrayList<>();
        String[] lines = normalized.split("\n", -1);
        StringBuilder current = new StringBuilder();
        for (String line : lines) {
            if (line.length() > limit) {
                if (!current.isEmpty()) {
                    chunks.add(current.toString().trim());
                    current.setLength(0);
                }
                int start = 0;
                while (start < line.length()) {
                    int end = Math.min(start + limit, line.length());
                    chunks.add(line.substring(start, end));
                    start = end;
                }
                continue;
            }
            int projected = current.isEmpty() ? line.length() : current.length() + 1 + line.length();
            if (projected > limit && !current.isEmpty()) {
                chunks.add(current.toString().trim());
                current.setLength(0);
            }
            if (!current.isEmpty()) {
                current.append('\n');
            }
            current.append(line);
        }
        if (!current.isEmpty()) {
            chunks.add(current.toString().trim());
        }
        return chunks.isEmpty() ? List.of("") : List.copyOf(chunks);
    }

    /**
     * Builds a single Feishu interactive card JSON string.
     */
    public static String toInteractiveCardJson(String title, String markdownBody) {
        String safeTitle = (title == null || title.isBlank()) ? DEFAULT_TITLE : truncateTitle(title.trim());
        String safeBody = markdownBody == null ? "" : markdownBody;

        Map<String, Object> config = new LinkedHashMap<>();
        config.put("wide_screen_mode", true);

        Map<String, Object> headerTitle = new LinkedHashMap<>();
        headerTitle.put("tag", "plain_text");
        headerTitle.put("content", safeTitle);

        Map<String, Object> header = new LinkedHashMap<>();
        header.put("template", "blue");
        header.put("title", headerTitle);

        Map<String, Object> markdownElement = new LinkedHashMap<>();
        markdownElement.put("tag", "markdown");
        markdownElement.put("content", safeBody);

        Map<String, Object> card = new LinkedHashMap<>();
        card.put("config", config);
        card.put("header", header);
        card.put("elements", List.of(markdownElement));
        return JsonUtils.toJson(card);
    }

    /**
     * Converts Markdown into one or more Feishu interactive card JSON payloads,
     * appending part indicators (e.g. {@code (1/2)}) when split across multiple cards.
     */
    public static List<String> toInteractiveCardChunks(String markdown, String fallbackTitle, int maxChunkChars) {
        TitleAndBody extracted = extractTitleAndBody(markdown, fallbackTitle);
        List<String> chunks = splitChunks(extracted.body(), maxChunkChars);
        if (chunks.size() == 1) {
            return List.of(toInteractiveCardJson(extracted.title(), chunks.getFirst()));
        }
        List<String> cards = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            String partTitle = extracted.title() + " (" + (i + 1) + "/" + chunks.size() + ")";
            cards.add(toInteractiveCardJson(partTitle, chunks.get(i)));
        }
        return List.copyOf(cards);
    }

    /**
     * Converts Markdown into one or more Feishu interactive card JSON payloads using {@link #DEFAULT_MAX_CHUNK_CHARS}.
     */
    public static List<String> toInteractiveCardChunks(String markdown, String fallbackTitle) {
        return toInteractiveCardChunks(markdown, fallbackTitle, DEFAULT_MAX_CHUNK_CHARS);
    }

    /**
     * Strips basic Markdown syntax for plain-text fallback delivery.
     */
    public static String toPlainText(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return "";
        }
        String text = normalizeLineEndings(markdown);
        text = FENCED_CODE_MARKER.matcher(text).replaceAll("");
        text = MARKDOWN_LINK.matcher(text).replaceAll("$1 ($2)");
        text = HEADING_PREFIX.matcher(text).replaceAll("");
        text = MARKDOWN_EMPHASIS.matcher(text).replaceAll("$2");
        return text.trim();
    }

    /**
     * Serializes a plain-text payload JSON ({@code {"text":"..."}}) for Feishu {@code msg_type=text}.
     */
    public static String toPlainTextContentJson(String text) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("text", text == null ? "" : text);
        return JsonUtils.toJson(payload);
    }

    private static String normalizeLineEndings(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static String truncateTitle(String title) {
        if (title.length() <= 100) {
            return title;
        }
        return title.substring(0, 97) + "...";
    }
}
