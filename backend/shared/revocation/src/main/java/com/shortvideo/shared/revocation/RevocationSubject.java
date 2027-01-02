package com.shortvideo.shared.revocation;

/**
 * What a revocation is against (brief section 16). The constant's name is the {@code subject_type}
 * column value and, lower-cased, part of the Redis key, so renaming one needs a data migration.
 */
public enum RevocationSubject {
    VIDEO,
    ACCOUNT
}
