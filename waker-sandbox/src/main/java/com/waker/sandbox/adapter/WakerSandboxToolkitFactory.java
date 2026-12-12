package com.waker.sandbox.adapter;

import com.waker.sandbox.SandboxEnvProvider;
import com.waker.sandbox.SandboxManager;
import com.waker.sandbox.tools.BashTool;
import com.waker.sandbox.tools.BuiltInFileTools;
import com.waker.sandbox.tools.UrlSafetyValidator;
import com.waker.sandbox.tools.WebTools;
import com.waker.sandbox.tools.WorkspaceChangeTracker;
import io.agentscope.core.tool.Toolkit;
import java.util.Collection;
import java.util.Objects;

/**
 * Factory registering Waker sandbox built-in tools into an AgentScope {@link Toolkit}
 * strictly gated by per-agent {@link SandboxToolCapabilities}.
 */
public final class WakerSandboxToolkitFactory {

    private final SandboxManager sandboxManager;
    private final WebTools webTools;
    private final WorkspaceChangeTracker changeTracker;
    private final SandboxEnvProvider envProvider;

    public WakerSandboxToolkitFactory(SandboxManager sandboxManager) {
        this(
                sandboxManager,
                new WebTools(new UrlSafetyValidator()),
                new WorkspaceChangeTracker(),
                SandboxEnvProvider.NOOP);
    }

    public WakerSandboxToolkitFactory(
            SandboxManager sandboxManager, WebTools webTools, WorkspaceChangeTracker changeTracker) {
        this(sandboxManager, webTools, changeTracker, SandboxEnvProvider.NOOP);
    }

    public WakerSandboxToolkitFactory(
            SandboxManager sandboxManager,
            WebTools webTools,
            WorkspaceChangeTracker changeTracker,
            SandboxEnvProvider envProvider) {
        this.sandboxManager = Objects.requireNonNull(sandboxManager, "sandboxManager must not be null");
        this.webTools = Objects.requireNonNull(webTools, "webTools must not be null");
        this.changeTracker = Objects.requireNonNull(changeTracker, "changeTracker must not be null");
        this.envProvider = envProvider == null ? SandboxEnvProvider.NOOP : envProvider;
    }

    public Toolkit createToolkit(String workspaceId, Collection<String> allowedTools) {
        return createToolkit(workspaceId, SandboxToolCapabilities.fromAllowedTools(allowedTools));
    }

    public Toolkit createToolkit(String workspaceId, SandboxToolCapabilities capabilities) {
        Toolkit toolkit = new Toolkit();
        registerTools(toolkit, workspaceId, capabilities);
        return toolkit;
    }

    public void registerTools(Toolkit toolkit, String workspaceId, Collection<String> allowedTools) {
        registerTools(toolkit, workspaceId, SandboxToolCapabilities.fromAllowedTools(allowedTools));
    }

    public void registerTools(Toolkit toolkit, String workspaceId, SandboxToolCapabilities capabilities) {
        Objects.requireNonNull(toolkit, "toolkit must not be null");
        Objects.requireNonNull(capabilities, "capabilities must not be null");

        if (capabilities.filesystem()) {
            BuiltInFileTools fileTools = new BuiltInFileTools(sandboxManager, workspaceId, changeTracker);
            toolkit.registerTool(new FilesystemToolAdapter(fileTools));
        }
        if (capabilities.shell()) {
            BashTool bashTool = new BashTool(sandboxManager, workspaceId, envProvider);
            toolkit.registerTool(new ShellToolAdapter(bashTool));
        }
        if (capabilities.web()) {
            toolkit.registerTool(new WebToolAdapter(webTools));
            if (webTools.hasSearchBackend()) {
                toolkit.registerTool(new WebSearchToolAdapter(webTools));
            }
        }
    }

    public WorkspaceChangeTracker changeTracker() {
        return changeTracker;
    }

    public SandboxManager sandboxManager() {
        return sandboxManager;
    }

    public WebTools webTools() {
        return webTools;
    }
}
