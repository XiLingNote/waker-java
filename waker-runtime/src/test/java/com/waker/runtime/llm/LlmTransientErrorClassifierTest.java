package com.waker.runtime.llm;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.WakerException;
import io.agentscope.extensions.model.openai.exception.OpenAIException;
import java.io.IOException;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import reactor.core.Exceptions;

class LlmTransientErrorClassifierTest {

    @Test
    void classifiesLiteLlmVertexUnavailableStreamErrorMappedTo400AsRetryable() {
        OpenAIException streamUnavailableMappedTo400 = OpenAIException.create(
                400,
                "OpenAI API error in streaming response: litellm.ServiceUnavailableError: "
                        + "Vertex_ai_betaException - UNAVAILABLE - This model is currently experiencing high demand. "
                        + "Spikes in demand are usually temporary. Please try again later.",
                "unknown_error",
                "{\"error\":{\"message\":\"litellm.ServiceUnavailableError: Vertex_ai_betaException - UNAVAILABLE\"}}");

        assertTrue(LlmTransientErrorClassifier.isRetryable(streamUnavailableMappedTo400));
        assertTrue(LlmTransientErrorClassifier.isRetryable(
                Exceptions.retryExhausted("Retries exhausted: 3/3", streamUnavailableMappedTo400)));
    }

    @Test
    void classifiesStandardTransientHttpAndNetworkErrorsAsRetryable() {
        assertTrue(LlmTransientErrorClassifier.isRetryable(
                OpenAIException.create(503, "Service Unavailable", "503", null)));
        assertTrue(LlmTransientErrorClassifier.isRetryable(
                OpenAIException.create(429, "Too Many Requests", "rate_limit_exceeded", null)));
        assertTrue(LlmTransientErrorClassifier.isRetryable(
                OpenAIException.create(400, "Model is overloaded", "overloaded_error", null)));
        assertTrue(LlmTransientErrorClassifier.isRetryable(new IOException("Connection reset")));
        assertTrue(LlmTransientErrorClassifier.isRetryable(new TimeoutException("Read timed out")));
    }

    @Test
    void rejectsNonRetryableClientAuthNotFoundAndLocalErrors() {
        assertFalse(LlmTransientErrorClassifier.isRetryable(null));
        assertFalse(LlmTransientErrorClassifier.isRetryable(
                OpenAIException.create(401, "Invalid API key", "invalid_api_key", null)));
        assertFalse(LlmTransientErrorClassifier.isRetryable(
                OpenAIException.create(403, "Permission denied", "permission_denied", null)));
        assertFalse(LlmTransientErrorClassifier.isRetryable(
                OpenAIException.create(404, "The model does not exist", "model_not_found", null)));
        assertFalse(LlmTransientErrorClassifier.isRetryable(
                OpenAIException.create(400, "Invalid JSON schema in tool definition", "invalid_request_error", null)));
        assertFalse(LlmTransientErrorClassifier.isRetryable(
                OpenAIException.create(400, "maximum context length exceeded", "context_length_exceeded", null)));
        assertFalse(LlmTransientErrorClassifier.isRetryable(
                new WakerException("LLM_BACKGROUND_DEFERRED", "Background call deferred")));
    }

    @Test
    void unwrapsRetryExhaustedAndDetectsModelNotFound() {
        OpenAIException root = OpenAIException.create(503, "Service unavailable", "service_unavailable", null);
        Throwable wrapped = Exceptions.retryExhausted("Retries exhausted: 3/3", root);

        assertSame(root, LlmTransientErrorClassifier.unwrapRetryExhausted(wrapped));
        assertSame(root, LlmTransientErrorClassifier.unwrapRetryExhausted(root));

        assertTrue(LlmTransientErrorClassifier.isModelNotFound(
                OpenAIException.create(404, "Model not found", "model_not_found", null)));
        assertFalse(LlmTransientErrorClassifier.isModelNotFound(root));
    }
}
