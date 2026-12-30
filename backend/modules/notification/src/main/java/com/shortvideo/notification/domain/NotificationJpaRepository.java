package com.shortvideo.notification.domain;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

interface NotificationJpaRepository extends JpaRepository<NotificationEntity, UUID> {

    /** First page: newest first, bounded. */
    List<NotificationEntity> findByRecipientAccountIdAndRetractedAtIsNullOrderByCreatedAtDescNotificationIdDesc(
            UUID recipientAccountId, Pageable pageable);

    /**
     * Keyset continuation of the above. Ordered by {@code (createdAt, id)} and
     * seeking strictly before the cursor, so a notification arriving between two
     * page fetches cannot shift a row across the boundary and make it appear
     * twice or not at all.
     */
    @Query("""
            SELECT n FROM NotificationEntity n
            WHERE n.recipientAccountId = :recipientId
              AND n.retractedAt IS NULL
              AND (n.createdAt < :cursorCreatedAt
                   OR (n.createdAt = :cursorCreatedAt AND n.notificationId < :cursorId))
            ORDER BY n.createdAt DESC, n.notificationId DESC
            """)
    List<NotificationEntity> findPageAfter(
            @Param("recipientId") UUID recipientAccountId,
            @Param("cursorCreatedAt") Instant cursorCreatedAt,
            @Param("cursorId") UUID cursorId,
            Pageable pageable);

    /**
     * Marks every unread notification for one recipient as read, in one
     * statement.
     *
     * <p>The client previously looped its unread list and issued one POST per
     * row, so clearing twenty notifications was twenty round trips -- and the
     * count it looped over was whatever happened to be on screen, so anything
     * older stayed unread regardless.
     *
     * @return how many rows were actually updated.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE NotificationEntity n SET n.read = true, n.updatedAt = :now
            WHERE n.recipientAccountId = :recipientId AND n.read = false AND n.retractedAt IS NULL
            """)
    int markAllRead(@Param("recipientId") UUID recipientAccountId, @Param("now") Instant now);

    /**
     * Marks unread notifications up to and including the given server-issued timestamp so items
     * that arrived after the client loaded its list remain unread.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE NotificationEntity n SET n.read = true, n.updatedAt = :now
            WHERE n.recipientAccountId = :recipientId
              AND n.read = false
              AND n.retractedAt IS NULL
              AND n.createdAt <= :upToCreatedAt
            """)
    int markAllReadUpTo(
            @Param("recipientId") UUID recipientAccountId,
            @Param("upToCreatedAt") Instant upToCreatedAt,
            @Param("now") Instant now);

    /**
     * Tie-broken watermark matching the list ordering {@code (createdAt DESC, notificationId DESC)}:
     * rows with the same instant but a higher id arrived "ahead" of the client's top item and stay
     * unread.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE NotificationEntity n SET n.read = true, n.updatedAt = :now
            WHERE n.recipientAccountId = :recipientId
              AND n.read = false
              AND n.retractedAt IS NULL
              AND (n.createdAt < :upToCreatedAt
                   OR (n.createdAt = :upToCreatedAt AND n.notificationId <= :upToNotificationId))
            """)
    int markAllReadUpToPosition(
            @Param("recipientId") UUID recipientAccountId,
            @Param("upToCreatedAt") Instant upToCreatedAt,
            @Param("upToNotificationId") UUID upToNotificationId,
            @Param("now") Instant now);

    long countByRecipientAccountIdAndReadIsFalseAndRetractedAtIsNull(UUID recipientAccountId);

    /**
     * Inserts a keyed notification without failing when another thread inserts the same key at the
     * same time. In PostgreSQL a unique-violation error aborts the whole transaction (including the
     * inbox claim) and forces a Kafka retry that blocks the partition.
     *
     * @return 1 when a row was inserted, 0 when the key already existed for this recipient
     */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            INSERT INTO notification.notification (
                notification_id, recipient_account_id, type, message, related_video_id, actor_id,
                dedupe_key, related_comment_id, read, aggregate_version, created_at, updated_at
            ) VALUES (
                :notificationId, :recipientId, :type, :message, CAST(:relatedVideoId AS uuid),
                CAST(:actorId AS uuid), :dedupeKey, CAST(:relatedCommentId AS uuid), false, 0,
                CAST(:now AS timestamptz), CAST(:now AS timestamptz)
            )
            ON CONFLICT (recipient_account_id, dedupe_key) WHERE dedupe_key IS NOT NULL DO NOTHING
            """, nativeQuery = true)
    int insertIfAbsent(
            @Param("notificationId") UUID notificationId,
            @Param("recipientId") UUID recipientAccountId,
            @Param("type") String type,
            @Param("message") String message,
            @Param("relatedVideoId") UUID relatedVideoId,
            @Param("actorId") UUID actorId,
            @Param("dedupeKey") String dedupeKey,
            @Param("relatedCommentId") UUID relatedCommentId,
            @Param("now") Instant now);

    @Query(value = """
            SELECT EXISTS (
                SELECT 1 FROM notification.notification_preference
                WHERE account_id = :accountId AND notification_type = :type AND muted = true
            )
            """, nativeQuery = true)
    boolean isTypeMuted(@Param("accountId") UUID accountId, @Param("type") String type);

    @Query(value = """
            SELECT notification_type FROM notification.notification_preference
            WHERE account_id = :accountId AND muted = true
            """, nativeQuery = true)
    List<String> findMutedTypes(@Param("accountId") UUID accountId);

    @Modifying(flushAutomatically = true)
    @Query(value = """
            INSERT INTO notification.notification_preference (account_id, notification_type, muted, updated_at)
            VALUES (:accountId, :type, :muted, CAST(:now AS timestamptz))
            ON CONFLICT (account_id, notification_type)
            DO UPDATE SET muted = EXCLUDED.muted, updated_at = EXCLUDED.updated_at
            """, nativeQuery = true)
    void setTypeMuted(
            @Param("accountId") UUID accountId,
            @Param("type") String type,
            @Param("muted") boolean muted,
            @Param("now") Instant now);

    /**
     * Bounds lock waits inside the current transaction so a stuck session holding the same advisory
     * lock fails fast instead of pinning a HikariCP connection indefinitely (matching UploadService).
     * {@code LOCAL} keeps the setting scoped to this transaction so it does not leak across the pool.
     */
    @Modifying
    @Query(value = "SET LOCAL lock_timeout = '5s'", nativeQuery = true)
    void setLockTimeout();

    /**
     * Serialises comment creation and removal for the same comment id (across concurrent retries or
     * DLT replays). Namespaced so it cannot collide with advisory locks in other modules.
     */
    @Query(value = """
            SELECT 1 FROM (
                SELECT pg_advisory_xact_lock(hashtextextended('notification.comment:' || CAST(:commentId AS text), 0))
            ) l
            """, nativeQuery = true)
    int lockComment(@Param("commentId") UUID commentId);

    @Modifying(flushAutomatically = true)
    @Query(value = """
            INSERT INTO notification.removed_comment (comment_id)
            VALUES (:commentId)
            ON CONFLICT (comment_id) DO NOTHING
            """, nativeQuery = true)
    void recordRemovedComment(@Param("commentId") UUID commentId);

    @Query(value = """
            SELECT EXISTS (
                SELECT 1 FROM notification.removed_comment
                WHERE comment_id IN (:commentIds)
            )
            """, nativeQuery = true)
    boolean anyRemovedComment(@Param("commentIds") List<UUID> commentIds);

    /** Locks the row, so a removal and a new comment folding into it cannot miss each other. */
    @Query(value = """
            SELECT notification_id FROM notification.notification
            WHERE recipient_account_id = :recipientId AND dedupe_key = :dedupeKey
            FOR UPDATE
            """, nativeQuery = true)
    Optional<UUID> lockByDedupeKey(
            @Param("recipientId") UUID recipientAccountId, @Param("dedupeKey") String dedupeKey);

    @Modifying(flushAutomatically = true)
    @Query(value = """
            INSERT INTO notification.notification_comment (notification_id, comment_id, parent_comment_id)
            VALUES (:notificationId, :commentId, :parentCommentId)
            ON CONFLICT DO NOTHING
            """, nativeQuery = true)
    void addComment(
            @Param("notificationId") UUID notificationId,
            @Param("commentId") UUID commentId,
            @Param("parentCommentId") UUID parentCommentId);

    /** Brings a withdrawn notification back, pointing at a newer comment under the same key. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE NotificationEntity n SET n.retractedAt = NULL, n.relatedCommentId = :commentId
            WHERE n.notificationId = :notificationId AND n.retractedAt IS NOT NULL
            """)
    int restoreRetracted(@Param("notificationId") UUID notificationId, @Param("commentId") UUID commentId);

    /**
     * Locks every notification standing for this comment, or for a reply that went with it. In id
     * order, so that two removals cannot deadlock.
     */
    @Query(value = """
            SELECT n.notification_id FROM notification.notification n
            WHERE n.notification_id IN (
                SELECT c.notification_id FROM notification.notification_comment c
                WHERE c.comment_id = :commentId OR c.parent_comment_id = :commentId)
            ORDER BY n.notification_id
            FOR UPDATE
            """, nativeQuery = true)
    List<UUID> lockAbout(@Param("commentId") UUID commentId);

    @Modifying(flushAutomatically = true)
    @Query(value = """
            DELETE FROM notification.notification_comment
            WHERE comment_id = :commentId OR parent_comment_id = :commentId
            """, nativeQuery = true)
    void removeComment(@Param("commentId") UUID commentId);

    /**
     * After comments were taken off these: each opens on the oldest it still stands for, and one
     * with none left is withdrawn.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE notification.notification n
            SET related_comment_id = COALESCE(
                    (SELECT c.comment_id FROM notification.notification_comment c
                     WHERE c.notification_id = n.notification_id
                     ORDER BY c.added_at, c.comment_id LIMIT 1),
                    n.related_comment_id),
                retracted_at = CASE
                    WHEN EXISTS (SELECT 1 FROM notification.notification_comment c
                                 WHERE c.notification_id = n.notification_id) THEN NULL
                    ELSE CAST(:now AS timestamptz) END
            WHERE n.notification_id IN (:notificationIds)
            """, nativeQuery = true)
    void repointOrRetract(@Param("notificationIds") List<UUID> notificationIds, @Param("now") Instant now);
}
