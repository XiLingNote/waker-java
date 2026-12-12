package com.waker.storage.thread;

import com.waker.common.json.JsonUtils;
import java.time.Instant;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;

/**
 * Shared metadata/goal JSON parsing and sorting helpers for {@link ThreadMetaRecord} across JDBC and InMemory stores.
 */
public final class ThreadMetaJsonHelper {

    public static final Comparator<ThreadMetaRecord> PINNED_THEN_UPDATED_DESC = (left, right) -> {
        boolean leftPinned = isPinned(left);
        boolean rightPinned = isPinned(right);
        if (leftPinned != rightPinned) {
            return leftPinned ? -1 : 1;
        }
        Instant leftUpdated = left == null ? null : left.updatedAt();
        Instant rightUpdated = right == null ? null : right.updatedAt();
        if (leftUpdated != null && rightUpdated != null) {
            int cmp = rightUpdated.compareTo(leftUpdated);
            if (cmp != 0) {
                return cmp;
            }
        } else if (leftUpdated != null) {
            return -1;
        } else if (rightUpdated != null) {
            return 1;
        }
        String leftId = left == null || left.threadId() == null ? "" : left.threadId();
        String rightId = right == null || right.threadId() == null ? "" : right.threadId();
        return leftId.compareTo(rightId);
    };

    private ThreadMetaJsonHelper() {}

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseJsonObject(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = JsonUtils.fromJson(json, Map.class);
            return parsed == null ? Map.of() : parsed;
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    public static boolean isPinned(ThreadMetaRecord record) {
        if (record == null) {
            return false;
        }
        return asBoolean(parseJsonObject(record.metadataJson()).get("pinned"));
    }

    public static boolean isArchived(ThreadMetaRecord record) {
        if (record == null) {
            return false;
        }
        return asBoolean(parseJsonObject(record.metadataJson()).get("archived"));
    }

    public static boolean matchesArchiveFilter(
            ThreadMetaRecord record, boolean includeArchived, boolean archivedOnly) {
        boolean archived = isArchived(record);
        if (archivedOnly) {
            return archived;
        }
        return includeArchived || !archived;
    }

    public static Optional<String> extractActiveGoalObjective(String goalStateJson) {
        Map<String, Object> goalMap = parseJsonObject(goalStateJson);
        if (goalMap.isEmpty()) {
            return Optional.empty();
        }
        Object rawObjective = goalMap.get("objective");
        if (rawObjective == null) {
            return Optional.empty();
        }
        String objective = String.valueOf(rawObjective).trim();
        if (objective.isEmpty()) {
            return Optional.empty();
        }
        Object activeFlag = goalMap.get("active");
        if (activeFlag != null && !asBoolean(activeFlag)) {
            return Optional.empty();
        }
        return Optional.of(objective);
    }

    public static boolean asBoolean(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof String s) {
            return Boolean.parseBoolean(s.trim());
        }
        return false;
    }
}
