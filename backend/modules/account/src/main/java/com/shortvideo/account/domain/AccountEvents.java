package com.shortvideo.account.domain;

import com.shortvideo.account.api.AccountState;

/**
 * Canonical absolute-state payloads (brief section 10).
 *
 * <p>One event per aggregate transition, carrying the complete resulting state so
 * a consumer can apply it without replaying history.
 */
public final class AccountEvents {

    public record AccountStateChanged(
            String accountId,
            String displayName,
            AccountState state,
            long aggregateVersion,
            String reason) {}

    /** Absolute state of the identity fields other modules copy, as of {@code aggregateVersion}. */
    public record AccountProfileChanged(String accountId, String displayName, String handle, long aggregateVersion) {}

    private AccountEvents() {}
}
