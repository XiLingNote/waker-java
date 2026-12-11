package com.waker.server.channel.policy;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Fail-closed allowlist checker for external IM user IDs.
 */
public final class ChannelAllowedUsers {

    private final boolean restricted;
    private final Set<String> allowedIds;

    private ChannelAllowedUsers(boolean restricted, Set<String> allowedIds) {
        this.restricted = restricted;
        this.allowedIds = Set.copyOf(allowedIds);
    }

    public static ChannelAllowedUsers allowAll() {
        return new ChannelAllowedUsers(false, Set.of());
    }

    public static ChannelAllowedUsers parse(Object raw) {
        if (raw == null) {
            return allowAll();
        }
        if (raw instanceof Collection<?> col) {
            if (col.isEmpty()) {
                return allowAll();
            }
            Set<String> ids = new LinkedHashSet<>();
            for (Object entry : col) {
                String normalized = normalizeEntry(entry);
                if (normalized != null) {
                    ids.add(normalized);
                }
            }
            return new ChannelAllowedUsers(true, ids);
        }
        if (raw instanceof String str) {
            String trimmed = str.trim();
            if (trimmed.isEmpty()) {
                return allowAll();
            }
            Set<String> ids = new LinkedHashSet<>();
            for (String part : trimmed.split("[,;\\s]+")) {
                if (!part.isBlank()) {
                    ids.add(part.trim());
                }
            }
            return new ChannelAllowedUsers(true, ids);
        }
        String single = normalizeEntry(raw);
        if (single == null) {
            return new ChannelAllowedUsers(true, Set.of());
        }
        return new ChannelAllowedUsers(true, Set.of(single));
    }

    public boolean isAllowed(String externalUserId) {
        if (!restricted) {
            return true;
        }
        if (externalUserId == null || externalUserId.isBlank()) {
            return false;
        }
        return allowedIds.contains(externalUserId.trim());
    }

    public boolean isRestricted() {
        return restricted;
    }

    public Set<String> allowedIds() {
        return allowedIds;
    }

    private static String normalizeEntry(Object entry) {
        if (entry == null || entry instanceof Boolean) {
            return null;
        }
        if (entry instanceof Number num) {
            double d = num.doubleValue();
            if (!Double.isFinite(d) || Math.rint(d) != d) {
                return null;
            }
            return Long.toString(num.longValue());
        }
        String s = entry.toString().trim();
        return s.isEmpty() ? null : s;
    }
}
