package com.waker.storage.channel;

import java.util.List;
import java.util.Optional;

/**
 * Repository contract for user-owned IM channel connections ({@code channel_connections}).
 */
public interface ChannelConnectionRepository {

    ChannelConnectionRecord upsertConnected(
            String ownerUserId,
            String provider,
            String externalAccountId,
            String externalAccountName,
            String workspaceId,
            String workspaceName,
            String scopesJson,
            String metadataJson);

    Optional<ChannelConnectionRecord> findByProviderAndExternalAccount(String provider, String externalAccountId);

    Optional<ChannelConnectionRecord> findConnectedByProviderAndExternalAccount(
            String provider, String externalAccountId);

    List<ChannelConnectionRecord> listByOwner(String ownerUserId);

    List<ChannelConnectionRecord> listConnectedByOwnerAndProvider(String ownerUserId, String provider);

    int disconnectByIdAndOwner(String connectionId, String ownerUserId);

    int disconnectAllByProvider(String provider);
}
