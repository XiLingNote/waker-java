package com.waker.sandbox.adapter;

import com.waker.sandbox.tools.BuiltInFileTools;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.util.List;
import java.util.Objects;

/**
 * AgentScope {@code @Tool} adapter exposing workspace-isolated filesystem operations.
 */
public final class FilesystemToolAdapter {

    private final BuiltInFileTools fileTools;

    public FilesystemToolAdapter(BuiltInFileTools fileTools) {
        this.fileTools = Objects.requireNonNull(fileTools, "fileTools must not be null");
    }

    @Tool(
            name = "read_file",
            description = "Read a UTF-8 text file within the workspace with line numbers.",
            readOnly = true,
            concurrencySafe = true)
    public String readFile(
            @ToolParam(name = "path", description = "Relative path inside the workspace") String path,
            @ToolParam(name = "offset_line", description = "1-based starting line number (default 1)", required = false)
                    Integer offsetLine,
            @ToolParam(name = "limit_lines", description = "Maximum lines to read (default 500)", required = false)
                    Integer limitLines) {
        return fileTools.readFile(path, offsetLine, limitLines);
    }

    @Tool(
            name = "write_file",
            description = "Create or overwrite a UTF-8 text file within the workspace.",
            readOnly = false)
    public String writeFile(
            @ToolParam(name = "path", description = "Relative path inside the workspace") String path,
            @ToolParam(name = "content", description = "UTF-8 file content to write") String content) {
        return fileTools.writeFile(path, content);
    }

    @Tool(
            name = "edit_file",
            description = "Replace exact string occurrences inside an existing workspace text file.",
            readOnly = false)
    public String editFile(
            @ToolParam(name = "path", description = "Relative path inside the workspace") String path,
            @ToolParam(name = "old_str", description = "Exact text to replace") String oldStr,
            @ToolParam(name = "new_str", description = "Replacement text") String newStr,
            @ToolParam(
                            name = "replace_all",
                            description = "Whether to replace all occurrences (default false)",
                            required = false)
                    Boolean replaceAll) {
        return fileTools.editFile(path, oldStr, newStr, Boolean.TRUE.equals(replaceAll));
    }

    @Tool(
            name = "list_dir",
            description = "List files and subdirectories inside a workspace directory.",
            readOnly = true,
            concurrencySafe = true)
    public List<BuiltInFileTools.DirectoryEntry> listDir(
            @ToolParam(name = "path", description = "Relative directory path (default '.')", required = false)
                    String path) {
        return fileTools.listDir(path);
    }

    @Tool(
            name = "grep_search",
            description = "Search workspace text files using a regular expression pattern.",
            readOnly = true,
            concurrencySafe = true)
    public List<BuiltInFileTools.GrepMatch> grepSearch(
            @ToolParam(name = "pattern", description = "Regular expression pattern to search") String pattern,
            @ToolParam(
                            name = "path",
                            description = "Relative directory or file path to search (default '.')",
                            required = false)
                    String path,
            @ToolParam(name = "max_matches", description = "Maximum number of matches to return", required = false)
                    Integer maxMatches) {
        return fileTools.grepSearch(pattern, path, maxMatches);
    }
}
