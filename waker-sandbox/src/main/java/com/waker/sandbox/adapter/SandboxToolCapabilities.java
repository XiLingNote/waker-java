package com.waker.sandbox.adapter;

import java.util.Collection;
import java.util.Locale;

/**
 * Capability flags controlling which sandbox tool families are exposed to an AgentScope {@code Toolkit}.
 */
public record SandboxToolCapabilities(boolean filesystem, boolean shell, boolean web) {

    public static SandboxToolCapabilities all() {
        return new SandboxToolCapabilities(true, true, true);
    }

    public static SandboxToolCapabilities none() {
        return new SandboxToolCapabilities(false, false, false);
    }

    public static SandboxToolCapabilities of(boolean filesystem, boolean shell, boolean web) {
        return new SandboxToolCapabilities(filesystem, shell, web);
    }

    public static SandboxToolCapabilities fromAllowedTools(Collection<String> allowedTools) {
        if (allowedTools == null || allowedTools.isEmpty()) {
            return none();
        }
        boolean fs = false;
        boolean sh = false;
        boolean wb = false;
        for (String tool : allowedTools) {
            if (tool == null || tool.isBlank()) {
                continue;
            }
            String normalized = tool.trim().toLowerCase(Locale.ROOT);
            switch (normalized) {
                case "filesystem" -> fs = true;
                case "shell", "bash" -> sh = true;
                case "web" -> wb = true;
                default -> {
                    // Ignore non-sandbox capabilities (e.g., memory, knowledge)
                }
            }
        }
        return new SandboxToolCapabilities(fs, sh, wb);
    }
}
