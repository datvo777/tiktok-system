package com.shortvideo.notification.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;

/**
 * One row per delivered notification (brief section 20, Milestone 7). Created
 * once by a durable-inbox-guarded event reaction (so a redelivered domain event
 * has exactly one user-visible effect — the acceptance criterion "duplicate
 * notification delivery has one user-visible effect") and mutated only by
 * {@code markRead}.
 */
@Entity
@Table(name = "notification", schema = "notification")
public class NotificationEntity {

    @Id
    @Column(name = "notification_id", nullable = false, updatable = false)
    private UUID notificationId;

    @Column(name = "recipient_account_id", nullable = false, updatable = false)
    private UUID recipientAccountId;

    @Column(name = "type", nullable = false, length = 50, updatable = false)
    private String type;

    @Column(name = "message", nullable = false, length = 600, updatable = false)
    private String message;

    @Column(name = "related_video_id", updatable = false)
    private UUID relatedVideoId;

    /** Who triggered this notification when it is a social event; null for legacy/system rows. */
    @Column(name = "actor_id", updatable = false)
    private UUID actorId;

    /** What this notification is about, when the same cause must notify only once; else null. */
    @Column(name = "dedupe_key", updatable = false, length = 120)
    private String dedupeKey;

    // Never written by an entity flush: a mark-as-read of a row loaded before a removal must not
    // put the old values back. Changes go through the repository's update queries.
    /** The comment this opens on; all the ones it stands for are in notification_comment. */
    @Column(name = "related_comment_id", updatable = false)
    private UUID relatedCommentId;

    /** When the last comment this was about was removed; a row with a value here is not shown. */
    @Column(name = "retracted_at", insertable = false, updatable = false)
    private Instant retractedAt;

    @Column(name = "read", nullable = false)
    private boolean read;

    @Version
    @Column(name = "aggregate_version", nullable = false)
    private long aggregateVersion;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected NotificationEntity() {}

    public NotificationEntity(
            UUID notificationId, UUID recipientAccountId, String type, String message, UUID relatedVideoId) {
        this(notificationId, recipientAccountId, type, message, relatedVideoId, null);
    }

    public NotificationEntity(
            UUID notificationId,
            UUID recipientAccountId,
            String type,
            String message,
            UUID relatedVideoId,
            String dedupeKey) {
        this.dedupeKey = dedupeKey;
        Instant now = Instant.now();
        this.notificationId = notificationId;
        this.recipientAccountId = recipientAccountId;
        this.type = type;
        this.message = message;
        this.relatedVideoId = relatedVideoId;
        this.read = false;
        this.createdAt = now;
        this.updatedAt = now;
    }

    void refersTo(UUID commentId) {
        this.relatedCommentId = commentId;
    }

    void triggeredBy(UUID actorId) {
        this.actorId = actorId;
    }

    public void markRead() {
        this.read = true;
        this.updatedAt = Instant.now();
    }

    public UUID getNotificationId() { return notificationId; }
    public UUID getRecipientAccountId() { return recipientAccountId; }
    public String getType() { return type; }
    public String getMessage() { return message; }
    public UUID getRelatedVideoId() { return relatedVideoId; }
    public UUID getActorId() { return actorId; }
    public String getDedupeKey() { return dedupeKey; }
    public UUID getRelatedCommentId() { return relatedCommentId; }
    public boolean isRead() { return read; }
    public long getAggregateVersion() { return aggregateVersion; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
