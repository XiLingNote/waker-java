package com.waker.runtime.llm;

import io.agentscope.core.model.Model;

/**
 * Factory creating Waker-managed AgentScope {@link Model} instances protected by LiteLLM sanitization and priority
 * concurrency limiting.
 */
@FunctionalInterface
public interface WakerLlmModelFactory {

    /**
     * Create a {@link Model} for the requested model name. When {@code modelName} is null or blank, the runtime's
     * configured default model is used.
     */
    Model createModel(String modelName);
}
