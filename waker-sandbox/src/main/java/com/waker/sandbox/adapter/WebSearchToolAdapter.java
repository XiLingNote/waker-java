package com.waker.sandbox.adapter;

import com.waker.sandbox.tools.WebTools;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.util.List;
import java.util.Objects;

/**
 * Optional AgentScope {@code @Tool} adapter exposing web search when a {@link WebTools.WebSearchBackend} is present.
 */
public final class WebSearchToolAdapter {

    private final WebTools webTools;

    public WebSearchToolAdapter(WebTools webTools) {
        this.webTools = Objects.requireNonNull(webTools, "webTools must not be null");
    }

    @Tool(
            name = "web_search",
            description = "Search the public web and return matching titles, URLs, and snippets.",
            readOnly = true,
            concurrencySafe = true)
    public List<WebTools.WebSearchResult> webSearch(
            @ToolParam(name = "query", description = "Search query text") String query,
            @ToolParam(name = "max_results", description = "Maximum search results (default 5)", required = false)
                    Integer maxResults) {
        int limit = maxResults == null ? 5 : maxResults;
        return webTools.webSearch(query, limit);
    }
}
