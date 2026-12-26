package com.shortvideo.shared.revocation;

import java.util.Set;

/**
 * The restrictive sources a revocation can come from, one per module that writes one. Shared so the
 * module that writes a source and the media path that decides whether to look past it cannot drift apart.
 */
public enum RevocationSource {

    /** A moderation rejection of a video. */
    MODERATION("MODERATION"),
    /** The suspension of an account. */
    ACCOUNT_SUSPENSION("ACCOUNT"),
    /** An admin lifecycle hold or removal of a video (quarantine, takedown). */
    LIFECYCLE("LIFECYCLE"),
    /**
     * An active source this build has no constant for, such as one written by a newer version. It is
     * only ever read, so that such a revocation stays visible and blocks like any other.
     */
    UNKNOWN(null);

    private final String storedValue;

    RevocationSource(String storedValue) {
        this.storedValue = storedValue;
    }

    /** The {@code source_type} column value and Redis hash field, which is not always the constant's name. */
    String storedValue() {
        if (storedValue == null) {
            throw new IllegalStateException(this + " cannot be written");
        }
        return storedValue;
    }

    static RevocationSource fromStoredValue(String value) {
        for (RevocationSource source : values()) {
            if (value.equals(source.storedValue)) {
                return source;
            }
        }
        return UNKNOWN;
    }

    /**
     * What a staff preview looks past: the decisions staff are there to review or investigate. A rejected
     * video has to be watchable to decide its appeal, and a suspended account's videos to investigate it.
     * Everything else (a lifecycle hold, a source added later) still blocks staff, as it blocks everyone.
     */
    public static Set<RevocationSource> ignoredByStaffPreview(RevocationSubject subjectType) {
        return switch (subjectType) {
            case VIDEO -> Set.of(MODERATION);
            case ACCOUNT -> Set.of(ACCOUNT_SUSPENSION);
        };
    }
}
