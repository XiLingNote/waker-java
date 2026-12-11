package com.waker.runtime.team;

import java.time.Instant;
import java.util.Map;

/**
 * Chronological timeline item aggregating team execution milestones and handoffs.
 */
public record TeamTimelineItem(
        Instant timestamp, String kind, String actor, String summary, Map<String, Object> details) {

    public TeamTimelineItem {
        details = details == null ? Map.of() : Map.copyOf(details);
    }
}
