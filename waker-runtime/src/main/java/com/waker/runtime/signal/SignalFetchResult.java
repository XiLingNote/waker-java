package com.waker.runtime.signal;

import java.util.List;

/**
 * Result returned by {@link SignalFetcher#fetch} containing parsed signal items and optional updated
 * source fingerprint (used by {@code web_diff} sources).
 */
public record SignalFetchResult(List<SignalItem> items, String nextFingerprint) {

    public SignalFetchResult {
        items = items == null ? List.of() : List.copyOf(items);
        nextFingerprint = (nextFingerprint == null || nextFingerprint.isBlank()) ? null : nextFingerprint.trim();
    }

    public static SignalFetchResult empty(String fingerprint) {
        return new SignalFetchResult(List.of(), fingerprint);
    }
}
