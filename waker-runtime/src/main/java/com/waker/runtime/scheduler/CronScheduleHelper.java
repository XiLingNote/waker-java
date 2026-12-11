package com.waker.runtime.scheduler;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import org.springframework.scheduling.support.CronExpression;

/**
 * Cron expression validator and next-trigger calculator supporting both 5-field Unix cron
 * and 6-field Spring cron expressions with explicit timezone handling.
 */
public final class CronScheduleHelper {

    private CronScheduleHelper() {}

    public static ZoneId parseZone(String timezone) {
        String tz = (timezone == null || timezone.isBlank()) ? "UTC" : timezone.trim();
        try {
            return ZoneId.of(tz);
        } catch (Exception ex) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Invalid timezone: " + tz, ex);
        }
    }

    public static CronExpression parseCron(String rawExpression) {
        if (rawExpression == null || rawExpression.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Cron expression must not be blank");
        }
        String normalized = normalizeExpression(rawExpression);
        try {
            return CronExpression.parse(normalized);
        } catch (IllegalArgumentException ex) {
            throw new WakerException(
                    ErrorCode.INVALID_ARGUMENT,
                    "Invalid cron expression '" + rawExpression + "': " + ex.getMessage(),
                    ex);
        }
    }

    public static String normalizeExpression(String rawExpression) {
        if (rawExpression == null || rawExpression.isBlank()) {
            throw new WakerException(ErrorCode.INVALID_ARGUMENT, "Cron expression must not be blank");
        }
        String trimmed = rawExpression.trim().replaceAll("\\s+", " ");
        String[] parts = trimmed.split(" ");
        if (parts.length == 5) {
            return "0 " + trimmed;
        }
        return trimmed;
    }

    public static Instant nextTrigger(String cronExpression, String timezone, Instant from) {
        CronExpression cron = parseCron(cronExpression);
        ZoneId zone = parseZone(timezone);
        ZonedDateTime base = (from == null ? Instant.now() : from).atZone(zone);
        ZonedDateTime next = cron.next(base);
        return next == null ? null : next.toInstant();
    }

    public static List<Instant> preview(String cronExpression, String timezone, Instant from, int count) {
        int safeCount = Math.max(1, Math.min(count, 20));
        CronExpression cron = parseCron(cronExpression);
        ZoneId zone = parseZone(timezone);
        ZonedDateTime cursor = (from == null ? Instant.now() : from).atZone(zone);
        List<Instant> results = new ArrayList<>(safeCount);
        for (int i = 0; i < safeCount; i++) {
            ZonedDateTime next = cron.next(cursor);
            if (next == null) {
                break;
            }
            results.add(next.toInstant());
            cursor = next;
        }
        return List.copyOf(results);
    }
}
