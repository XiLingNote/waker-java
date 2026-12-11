package com.waker.server.share;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.common.json.JsonUtils;
import com.waker.server.workspace.ArtifactService;
import com.waker.server.workspace.ThreadWorkspaceAccessService;
import com.waker.storage.share.ThreadShareRecord;
import com.waker.storage.share.ThreadShareRepository;
import com.waker.storage.thread.ThreadMetaRecord;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Manages owner-created thread share snapshots, public read views, and authenticated fork imports
 * integrated with AgentScope {@link AgentStateStore}.
 */
@Service
public final class ShareService {

    private static final int MAX_ACTIVE_SHARES_PER_THREAD = 10;
    private static final int MIN_TTL_SECONDS = 3600;
    private static final int MAX_TTL_SECONDS = 30 * 86400;
    private static final String AGENT_STATE_KEY = "agent_state";
    private static final String MEMORY_MESSAGES_KEY = "memory_messages";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final ThreadShareRepository shareRepository;
    private final ThreadWorkspaceAccessService threadAccess;
    private final ArtifactService artifactService;
    private final AgentStateStore agentStateStore;

    public ShareService(
            ThreadShareRepository shareRepository,
            ThreadWorkspaceAccessService threadAccess,
            ArtifactService artifactService,
            ObjectProvider<AgentStateStore> agentStateStoreProvider) {
        this.shareRepository = Objects.requireNonNull(shareRepository, "shareRepository must not be null");
        this.threadAccess = Objects.requireNonNull(threadAccess, "threadAccess must not be null");
        this.artifactService = Objects.requireNonNull(artifactService, "artifactService must not be null");
        this.agentStateStore = agentStateStoreProvider == null ? null : agentStateStoreProvider.getIfAvailable();
    }

    public ThreadShareRecord createShare(
            String threadId, String userId, String checkpointId, Integer expiresInSeconds) {
        ThreadMetaRecord thread = threadAccess.ensureOwnedThread(threadId, userId);
        Instant now = Instant.now();
        if (shareRepository.countActive(threadId, userId, now) >= MAX_ACTIVE_SHARES_PER_THREAD) {
            throw new WakerException(ErrorCode.CONFLICT, "Revoke an existing share link before creating another");
        }
        int ttl = expiresInSeconds == null ? 7 * 86400 : expiresInSeconds;
        if (ttl < MIN_TTL_SECONDS || ttl > MAX_TTL_SECONDS) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "expires_in_seconds must be between " + MIN_TTL_SECONDS + " and " + MAX_TTL_SECONDS);
        }

        List<Map<String, Object>> snapshotMessages = extractThreadMessages(userId, threadId);
        List<Map<String, Object>> artifacts = artifactService.listArtifacts(threadId, userId);

        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("title", thread.title() == null ? "" : thread.title());
        snapshot.put("messages", snapshotMessages);

        String resolvedCheckpointId = (checkpointId != null && !checkpointId.isBlank()) ? checkpointId.trim() : null;
        ThreadShareRecord record = new ThreadShareRecord(
                UUID.randomUUID().toString(),
                generateShareToken(),
                threadId,
                userId,
                resolvedCheckpointId,
                thread.messageSeq(),
                JsonUtils.toJson(snapshot),
                JsonUtils.toJson(artifacts),
                now.plusSeconds(ttl),
                null,
                now,
                now);
        shareRepository.create(record);
        return record;
    }

    public List<ThreadShareRecord> listOwned(String threadId, String userId) {
        threadAccess.checkReadableIfExists(threadId, userId);
        return shareRepository.listOwned(threadId, userId);
    }

    public void revoke(String threadId, String shareId, String userId) {
        threadAccess.checkReadableIfExists(threadId, userId);
        int updated = shareRepository.revoke(threadId, shareId, userId);
        if (updated == 0) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Share not found: " + shareId);
        }
    }

    public ThreadShareRecord requireActiveByToken(String shareToken) {
        if (shareToken == null || shareToken.isBlank()) {
            throw new WakerException(ErrorCode.NOT_FOUND, "Share unavailable");
        }
        return shareRepository
                .findActiveByToken(shareToken.trim(), Instant.now())
                .orElseThrow(() -> new WakerException(ErrorCode.NOT_FOUND, "Share unavailable"));
    }

    public ArtifactService.ArtifactFile readSharedArtifact(String shareToken, String path) {
        ThreadShareRecord share = requireActiveByToken(shareToken);
        return artifactService.readArtifactInternal(share.threadId(), path);
    }

    @SuppressWarnings("unchecked")
    public ThreadMetaRecord forkShare(String shareToken, String targetUserId) {
        ThreadShareRecord share = requireActiveByToken(shareToken);
        Map<String, Object> snapshot = JsonUtils.fromJson(share.snapshotJson(), Map.class);
        String title = snapshot != null && snapshot.get("title") != null
                ? String.valueOf(snapshot.get("title"))
                : "Forked Conversation";
        ThreadMetaRecord forked = threadAccess.createThread(
                targetUserId, title, "general-assistant", null, Map.of("forked_from_share", share.id()));

        if (agentStateStore != null && snapshot != null && snapshot.get("messages") instanceof List<?> rawList) {
            List<Msg> copiedMsgs = new ArrayList<>();
            for (Object item : rawList) {
                if (item instanceof Map<?, ?> rawMap) {
                    copiedMsgs.add(toAgentScopeMsg((Map<String, Object>) rawMap));
                }
            }
            if (!copiedMsgs.isEmpty()) {
                AgentState restoredState = AgentState.builder()
                        .sessionId(forked.threadId())
                        .userId(targetUserId)
                        .context(copiedMsgs)
                        .build();
                agentStateStore.save(targetUserId, forked.threadId(), AGENT_STATE_KEY, restoredState);
            }
        }
        return forked;
    }

    private List<Map<String, Object>> extractThreadMessages(String userId, String threadId) {
        if (agentStateStore == null) {
            return List.of();
        }
        List<Msg> msgs = readMsgsForUserOrAnon(userId, threadId);
        if (msgs.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> serialized = new ArrayList<>(msgs.size());
        for (Msg msg : msgs) {
            if (msg == null) {
                continue;
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", msg.getId() == null ? UUID.randomUUID().toString() : msg.getId());
            entry.put(
                    "role",
                    msg.getRole() == null ? "user" : msg.getRole().name().toLowerCase(Locale.ROOT));
            if (msg.getName() != null && !msg.getName().isBlank()) {
                entry.put("name", msg.getName());
            }
            entry.put("content", msg.getTextContent() == null ? "" : msg.getTextContent());
            serialized.add(entry);
        }
        return serialized;
    }

    private List<Msg> readMsgsForUserOrAnon(String userId, String threadId) {
        for (String candidateUser : List.of(userId, "")) {
            String effectiveUser = (candidateUser == null || candidateUser.isBlank()) ? null : candidateUser;
            Optional<AgentState> state =
                    agentStateStore.get(effectiveUser, threadId, AGENT_STATE_KEY, AgentState.class);
            if (state.isPresent()
                    && state.get().getContext() != null
                    && !state.get().getContext().isEmpty()) {
                return state.get().getContext();
            }
            List<Msg> legacy = agentStateStore.getList(effectiveUser, threadId, MEMORY_MESSAGES_KEY, Msg.class);
            if (legacy != null && !legacy.isEmpty()) {
                return legacy;
            }
        }
        return List.of();
    }

    private static Msg toAgentScopeMsg(Map<String, Object> m) {
        String id = m.get("id") == null ? UUID.randomUUID().toString() : String.valueOf(m.get("id"));
        String roleStr = m.get("role") == null ? "user" : String.valueOf(m.get("role"));
        MsgRole role =
                switch (roleStr.trim().toLowerCase(Locale.ROOT)) {
                    case "assistant" -> MsgRole.ASSISTANT;
                    case "system" -> MsgRole.SYSTEM;
                    case "tool" -> MsgRole.TOOL;
                    default -> MsgRole.USER;
                };
        String content = m.get("content") == null ? "" : String.valueOf(m.get("content"));
        Msg.Builder builder = Msg.builder().id(id).role(role).textContent(content);
        if (m.get("name") != null) {
            builder.name(String.valueOf(m.get("name")));
        }
        return builder.build();
    }

    private String generateShareToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
