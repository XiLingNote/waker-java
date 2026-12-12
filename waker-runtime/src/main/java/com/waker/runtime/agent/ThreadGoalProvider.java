package com.waker.runtime.agent;

import java.util.Optional;

/**
 * Resolves the optional active thread goal objective persisted on a conversation thread so
 * {@link WakerSessionContextHook} can inject it into the agent system prompt across turns until cleared.
 */
@FunctionalInterface
public interface ThreadGoalProvider {

    Optional<String> resolveActiveGoalObjective(String threadId, String userId);
}
