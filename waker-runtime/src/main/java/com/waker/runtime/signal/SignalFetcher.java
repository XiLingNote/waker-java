package com.waker.runtime.signal;

import com.waker.storage.signal.SignalSourceRecord;

/**
 * Pluggable fetcher retrieving normalized {@link SignalItem} batches from an external signal source.
 */
@FunctionalInterface
public interface SignalFetcher {

    SignalFetchResult fetch(SignalSourceRecord source);
}
