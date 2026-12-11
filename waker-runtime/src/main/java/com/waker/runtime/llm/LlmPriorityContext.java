package com.waker.runtime.llm;

import com.waker.common.limiter.PriorityLlmLimiter;
import java.util.Objects;
import java.util.function.Supplier;
import reactor.util.context.Context;
import reactor.util.context.ContextView;

/**
 * Propagates LLM scheduling priority across both Reactor Contexts and virtual/platform threads.
 * Defaults to {@link PriorityLlmLimiter.Priority#FOREGROUND} for interactive user traffic; proactive background
 * watchers and schedulers can run under {@link PriorityLlmLimiter.Priority#BACKGROUND}.
 */
public final class LlmPriorityContext {

    public static final String REACTOR_CONTEXT_KEY = "waker.llm.priority";

    private static final ThreadLocal<PriorityLlmLimiter.Priority> CURRENT = new ThreadLocal<>();

    private LlmPriorityContext() {}

    public static PriorityLlmLimiter.Priority current() {
        PriorityLlmLimiter.Priority priority = CURRENT.get();
        return priority != null ? priority : PriorityLlmLimiter.Priority.FOREGROUND;
    }

    public static PriorityLlmLimiter.Priority resolve(ContextView contextView) {
        if (contextView != null && contextView.hasKey(REACTOR_CONTEXT_KEY)) {
            Object value = contextView.get(REACTOR_CONTEXT_KEY);
            if (value instanceof PriorityLlmLimiter.Priority priority) {
                return priority;
            }
        }
        return current();
    }

    public static Context reactorContext(PriorityLlmLimiter.Priority priority) {
        Objects.requireNonNull(priority, "priority must not be null");
        return Context.of(REACTOR_CONTEXT_KEY, priority);
    }

    public static <T> T withPriority(PriorityLlmLimiter.Priority priority, Supplier<T> action) {
        Objects.requireNonNull(priority, "priority must not be null");
        Objects.requireNonNull(action, "action must not be null");
        PriorityLlmLimiter.Priority previous = CURRENT.get();
        CURRENT.set(priority);
        try {
            return action.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }
}
