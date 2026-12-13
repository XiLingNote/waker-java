package com.waker.storage.lark;

import java.util.List;
import java.util.Optional;

public interface LarkAutoReplySettingsRepository {

    Optional<LarkAutoReplySettingsRecord> findByUser(String userId);

    /** Inserts or updates settings, bumping {@code version}; returns the persisted record. */
    LarkAutoReplySettingsRecord save(LarkAutoReplySettingsRecord settings);

    List<LarkAutoReplySettingsRecord> listEnabled();
}
