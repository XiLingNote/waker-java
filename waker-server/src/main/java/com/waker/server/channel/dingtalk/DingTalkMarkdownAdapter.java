package com.waker.server.channel.dingtalk;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Adapts standard GFM Markdown for DingTalk's {@code sampleMarkdown} renderer.
 */
public final class DingTalkMarkdownAdapter {

    private static final Pattern FENCED_CODE_BLOCK = Pattern.compile("```(\\w*)\\n(.*?)```", Pattern.DOTALL);
    private static final Pattern INLINE_CODE = Pattern.compile("`([^`\\n]+)`");
    private static final Pattern HORIZONTAL_RULE = Pattern.compile("^-{3,}$", Pattern.MULTILINE);
    private static final Pattern TABLE_SEPARATOR = Pattern.compile("^\\|[-:| ]+\\|$");

    private DingTalkMarkdownAdapter() {}

    public static String adapt(String markdown) {
        if (markdown == null || markdown.isEmpty()) {
            return "";
        }
        String converted = replaceFencedCodeBlocks(markdown);
        converted = INLINE_CODE.matcher(converted).replaceAll("**$1**");
        converted = convertTables(converted);
        converted = HORIZONTAL_RULE.matcher(converted).replaceAll("───────────");
        return converted;
    }

    private static String replaceFencedCodeBlocks(String input) {
        Matcher matcher = FENCED_CODE_BLOCK.matcher(input);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            String lang = matcher.group(1);
            String code = matcher.group(2).replaceAll("\\n+$", "");
            StringBuilder quote = new StringBuilder();
            if (lang != null && !lang.isEmpty()) {
                quote.append("> **").append(lang).append("**\n");
            }
            String[] lines = code.split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                quote.append("> ").append(lines[i]);
                if (i < lines.length - 1) {
                    quote.append("\n");
                }
            }
            quote.append("\n");
            matcher.appendReplacement(sb, Matcher.quoteReplacement(quote.toString()));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private static String convertTables(String text) {
        String[] lines = text.split("\n", -1);
        List<String> out = new ArrayList<>(lines.length);
        int i = 0;
        while (i < lines.length) {
            String line = lines[i];
            if (i + 1 < lines.length
                    && line.trim().startsWith("|")
                    && TABLE_SEPARATOR.matcher(lines[i + 1].trim()).matches()) {
                List<String> headers = splitTableRow(line);
                i += 2;
                while (i < lines.length && lines[i].trim().startsWith("|")) {
                    List<String> cells = splitTableRow(lines[i]);
                    int pairs = Math.min(headers.size(), cells.size());
                    for (int c = 0; c < pairs; c++) {
                        out.add("> **" + headers.get(c) + "**: " + cells.get(c));
                    }
                    out.add("");
                    i++;
                }
            } else {
                out.add(line);
                i++;
            }
        }
        return String.join("\n", out);
    }

    private static List<String> splitTableRow(String row) {
        String[] rawCells = row.trim().split("(?<!\\\\)\\|", -1);
        List<String> cells = new ArrayList<>();
        int start = rawCells.length > 0 && rawCells[0].isEmpty() ? 1 : 0;
        int end = rawCells.length > start && rawCells[rawCells.length - 1].isEmpty()
                ? rawCells.length - 1
                : rawCells.length;
        for (int i = start; i < end; i++) {
            cells.add(rawCells[i].trim());
        }
        return cells;
    }
}
