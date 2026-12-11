package com.waker.runtime.llm;

import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.HttpTransportException;
import java.util.Objects;
import reactor.core.publisher.Flux;

/**
 * {@link HttpTransport} decorator that sanitizes outbound JSON request bodies before handing them to the underlying
 * AgentScope HTTP transport, ensuring LiteLLM-incompatible fields like {@code reasoning_effort} are never transmitted.
 */
public final class SanitizingHttpTransport implements HttpTransport {

    private final HttpTransport delegate;
    private final LlmRequestBodySanitizer sanitizer;

    public SanitizingHttpTransport(HttpTransport delegate, LlmRequestBodySanitizer sanitizer) {
        this.delegate = Objects.requireNonNull(delegate, "delegate must not be null");
        this.sanitizer = Objects.requireNonNull(sanitizer, "sanitizer must not be null");
    }

    @Override
    public HttpResponse execute(HttpRequest request) throws HttpTransportException {
        return delegate.execute(sanitizeRequest(request));
    }

    @Override
    public Flux<String> stream(HttpRequest request) {
        return delegate.stream(sanitizeRequest(request));
    }

    @Override
    public void close() {
        delegate.close();
    }

    HttpRequest sanitizeRequest(HttpRequest request) {
        if (request == null || request.getBody() == null) {
            return request;
        }
        String originalBody = request.getBody();
        String sanitizedBody = sanitizer.sanitize(originalBody);
        if (Objects.equals(originalBody, sanitizedBody)) {
            return request;
        }
        HttpRequest.Builder builder = HttpRequest.builder()
                .url(request.getUrl())
                .method(request.getMethod())
                .body(sanitizedBody);
        if (request.getHeaders() != null && !request.getHeaders().isEmpty()) {
            builder.headers(request.getHeaders());
        }
        return builder.build();
    }
}
