package com.waker.sandbox.adapter;

import com.waker.sandbox.tools.WebTools;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.util.Objects;

/**
 * AgentScope {@code @Tool} adapter exposing SSRF-protected web fetching.
 */
public final class WebToolAdapter {

    private final WebTools webTools;

    public WebToolAdapter(WebTools webTools) {
        this.webTools = Objects.requireNonNull(webTools, "webTools must not be null");
    }

    @Tool(
            name = "web_fetch",
            description = "Fetch content from a public HTTP or HTTPS URL with SSRF protection.",
            readOnly = true,
            concurrencySafe = true)
    public WebTools.WebFetchResult webFetch(
            @ToolParam(name = "url", description = "Public http or https URL to fetch") String url) {
        return webTools.webFetch(url);
    }
}
