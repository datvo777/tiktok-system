package com.shortvideo.shared.revocation;

import java.sql.Timestamp;
import java.time.Instant;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
public class JdbcRevocationStore implements DurableRevocationWriter, DurableRevocationReader {

    private static final String UPSERT = """
            INSERT INTO platform.revocation (
                subject_type, subject_id, source_type, source_version, active,
                reason, blocking_version, created_at, updated_at
            ) VALUES (?, ?, ?, ?, true, ?, ?, ?, ?)
            ON CONFLICT (subject_type, subject_id, source_type) DO UPDATE SET
                source_version = EXCLUDED.source_version,
                active = true,
                reason = EXCLUDED.reason,
                blocking_version = EXCLUDED.blocking_version,
                updated_at = EXCLUDED.updated_at,
                cleared_at = NULL
            WHERE platform.revocation.source_version < EXCLUDED.source_version
            """;

    private static final String CLEAR = """
            UPDATE platform.revocation
            SET active = false, cleared_at = ?, updated_at = ?
            WHERE subject_type = ? AND subject_id = ? AND source_type = ?
              AND active = true AND blocking_version = ?
            """;

    private static final String ACTIVE_FOR_SOURCE = """
            SELECT EXISTS (
                SELECT 1 FROM platform.revocation
                WHERE subject_type = ? AND subject_id = ? AND source_type = ? AND active = true
            )
            """;

    private static final String IS_ACTIVE = """
            SELECT EXISTS (
                SELECT 1 FROM platform.revocation
                WHERE subject_type = ? AND subject_id = ? AND active = true
            )
            """;

    private static final String ACTIVE_SOURCES = """
            SELECT source_type FROM platform.revocation
            WHERE subject_type = ? AND subject_id = ? AND active = true
            """;

    /**
     * Uses the same {@code (subject_type, subject_id) WHERE active} partial index as
     * {@link #IS_ACTIVE}; {@code = ANY(?)} keeps the statement text constant
     * regardless of how many subjects are asked about.
     */
    private static final String ACTIVE_AMONG = """
            SELECT DISTINCT subject_id FROM platform.revocation
            WHERE subject_type = ? AND active = true AND subject_id = ANY(?)
            """;

    private static final String ACTIVE_BLOCKING_VERSIONS = """
            SELECT subject_id, blocking_version FROM platform.revocation
            WHERE subject_type = ? AND source_type = ? AND active = true AND subject_id = ANY(?)
            """;

    /**
     * Keyset pages over the primary key, so the rebuild never holds more than one page: the order is
     * the key's own, which also keeps every source of one subject adjacent.
     */
    private static final String FIRST_ACTIVE_PAGE = """
            SELECT subject_type, subject_id, source_type, reason FROM platform.revocation
            WHERE active = true
            ORDER BY subject_type, subject_id, source_type
            LIMIT ?
            """;

    private static final String NEXT_ACTIVE_PAGE = """
            SELECT subject_type, subject_id, source_type, reason FROM platform.revocation
            WHERE active = true AND (subject_type, subject_id, source_type) > (?, ?, ?)
            ORDER BY subject_type, subject_id, source_type
            LIMIT ?
            """;

    private final JdbcTemplate jdbc;
    private final RevocationCache cache;

    public JdbcRevocationStore(JdbcTemplate jdbc, RevocationCache cache) {
        this.jdbc = jdbc;
        this.cache = cache;
    }

    @Override
    public void activate(RevocationCommand command) {
        requireTransaction();
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update(
                UPSERT,
                command.subjectType().name(),
                command.subjectId(),
                command.sourceType().storedValue(),
                command.sourceVersion(),
                command.reason(),
                command.sourceVersion(),
                now,
                now);
        afterCommit(() -> cache.putActive(
                command.subjectType().name(), command.subjectId(), command.sourceType().storedValue(), command.reason()));
    }

    @Override
    public void clear(RevocationClearCommand command) {
        requireTransaction();
        Timestamp now = Timestamp.from(Instant.now());
        int cleared = jdbc.update(
                CLEAR,
                now,
                now,
                command.subjectType().name(),
                command.subjectId(),
                command.sourceType().storedValue(),
                command.expectedBlockingVersion());
        // Nothing to clear is normal when it was already cleared. A block that is still active but was
        // not the one expected is not: the caller is about to record the subject as reinstated while
        // the media gateway, which reads this table, keeps refusing it, and nothing would say so.
        // Refusing rolls the caller's change back, so the two stay in agreement and the failure is loud.
        if (cleared == 0
                && Boolean.TRUE.equals(jdbc.queryForObject(
                        ACTIVE_FOR_SOURCE,
                        Boolean.class,
                        command.subjectType().name(),
                        command.subjectId(),
                        command.sourceType().storedValue()))) {
            throw new RevocationConflictException("Revocation of " + command.subjectType() + " " + command.subjectId()
                    + " by " + command.sourceType() + " is still active but was not set at version "
                    + command.expectedBlockingVersion() + "; refusing to report it cleared");
        }
        afterCommit(() -> cache.clearField(
                command.subjectType().name(), command.subjectId(), command.sourceType().storedValue()));
    }

    @Override
    public boolean isActive(RevocationSubject subjectType, String subjectId) {
        Boolean active = jdbc.queryForObject(IS_ACTIVE, Boolean.class, subjectType.name(), subjectId);
        return Boolean.TRUE.equals(active);
    }

    @Override
    public java.util.Set<RevocationSource> activeSources(RevocationSubject subjectType, String subjectId) {
        return jdbc.queryForList(ACTIVE_SOURCES, String.class, subjectType.name(), subjectId).stream()
                .map(RevocationSource::fromStoredValue)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    @Override
    public java.util.Set<String> activeAmong(RevocationSubject subjectType, java.util.Collection<String> subjectIds) {
        return activeAmongStored(subjectType.name(), subjectIds);
    }

    @Override
    public java.util.Map<String, Long> activeBlockingVersions(
            RevocationSubject subjectType,
            RevocationSource sourceType,
            java.util.Collection<String> subjectIds) {
        if (subjectIds.isEmpty()) {
            return java.util.Map.of();
        }
        String[] ids = subjectIds.toArray(String[]::new);
        java.util.Map<String, Long> versions = new java.util.HashMap<>();
        jdbc.query(
                ACTIVE_BLOCKING_VERSIONS,
                rs -> {
                    long version = rs.getLong("blocking_version");
                    if (!rs.wasNull()) {
                        versions.put(rs.getString("subject_id"), version);
                    }
                },
                subjectType.name(),
                sourceType.storedValue(),
                ids);
        return versions;
    }

    /** {@link #activeAmong} by the stored {@code subject_type}, which the rebuild reads back from cache keys. */
    java.util.Set<String> activeAmongStored(String subjectType, java.util.Collection<String> subjectIds) {
        if (subjectIds.isEmpty()) {
            return java.util.Set.of();
        }
        // subject_id is VARCHAR here (it holds both video and account ids), so the
        // array is bound as text rather than uuid.
        String[] ids = subjectIds.toArray(String[]::new);
        return new java.util.HashSet<>(jdbc.queryForList(ACTIVE_AMONG, String.class, subjectType, ids));
    }

    /**
     * Brief section 16: "After a Redis restart, rebuild hashes from active durable revocations."
     * One page of them, in key order, strictly after {@code after} (the start when null).
     */
    java.util.List<ActiveRevocation> findActivePage(ActiveRevocation after, int limit) {
        org.springframework.jdbc.core.RowMapper<ActiveRevocation> mapper = (rs, rowNum) -> new ActiveRevocation(
                rs.getString("subject_type"),
                rs.getString("subject_id"),
                rs.getString("source_type"),
                rs.getString("reason"));
        if (after == null) {
            return jdbc.query(FIRST_ACTIVE_PAGE, mapper, limit);
        }
        return jdbc.query(
                NEXT_ACTIVE_PAGE, mapper, after.subjectType(), after.subjectId(), after.sourceType(), limit);
    }

    private void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "DurableRevocationWriter must run inside the transaction that writes the "
                            + "authoritative state (brief section 9)");
        }
    }

    /** Redis update happens immediately after commit — never inside the DB transaction. */
    private void afterCommit(Runnable action) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }
}
