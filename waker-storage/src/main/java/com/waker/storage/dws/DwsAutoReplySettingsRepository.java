package com.waker.storage.dws;

import java.util.List;
import java.util.Optional;

public interface DwsAutoReplySettingsRepository {

    Optional<DwsAutoReplySettingsRecord> findByUser(String userId);

    /** Inserts or updates settings, bumping {@code version}; returns the persisted record. */
    DwsAutoReplySettingsRecord save(DwsAutoReplySettingsRecord settings);

    List<DwsAutoReplySettingsRecord> listEnabled();
}
