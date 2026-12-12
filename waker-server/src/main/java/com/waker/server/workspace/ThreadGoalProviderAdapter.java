package com.waker.server.workspace;

import com.waker.runtime.agent.ThreadGoalProvider;
import com.waker.storage.thread.ThreadMetaJsonHelper;
import com.waker.storage.thread.ThreadMetaRecord;
import com.waker.storage.thread.ThreadMetaRepository;
import java.util.Objects;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Resolves persisted thread goals from {@code threads_meta.goal_state_json} for {@link ThreadGoalProvider}.
 */
@Component
public final class ThreadGoalProviderAdapter implements ThreadGoalProvider {

    private final ThreadMetaRepository threadMetaRepository;

    public ThreadGoalProviderAdapter(ThreadMetaRepository threadMetaRepository) {
        this.threadMetaRepository =
                Objects.requireNonNull(threadMetaRepository, "threadMetaRepository must not be null");
    }

    @Override
    public Optional<String> resolveActiveGoalObjective(String threadId, String userId) {
        if (threadId == null || threadId.isBlank()) {
            return Optional.empty();
        }
        String trimmedThreadId = threadId.trim();
        Optional<ThreadMetaRecord> recordOpt = (userId != null && !userId.isBlank())
                ? threadMetaRepository.findByIdAndUser(trimmedThreadId, userId.trim())
                : threadMetaRepository.findById(trimmedThreadId);
        return recordOpt.flatMap(record -> ThreadMetaJsonHelper.extractActiveGoalObjective(record.goalStateJson()));
    }
}
