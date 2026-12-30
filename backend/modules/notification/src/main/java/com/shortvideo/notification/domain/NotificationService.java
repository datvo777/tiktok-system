package com.shortvideo.notification.domain;

import com.shortvideo.account.api.AccountDirectory;
import com.shortvideo.account.api.AccountView;
import com.shortvideo.shared.events.AggregateTypes;
import com.shortvideo.shared.events.EventEnvelope;
import com.shortvideo.shared.events.EventTypes;
import com.shortvideo.shared.outbox.OutboxWriter;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);
    private static final String PRODUCER = "short-video-backend";
    private static final String MODULE = "notification";

    private final NotificationJpaRepository repository;
    private final OutboxWriter outboxWriter;
    private final AccountDirectory accountDirectory;

    public NotificationService(
            NotificationJpaRepository repository, OutboxWriter outboxWriter, AccountDirectory accountDirectory) {
        this.repository = repository;
        this.outboxWriter = outboxWriter;
        this.accountDirectory = accountDirectory;
    }

    /**
     * Called by event-reaction listeners, each already guarded by its own
     * durable inbox claim before this runs (Rule 5) -- a redelivered domain
     * event never reaches this method twice, so no separate dedup key is
     * needed here for the "one user-visible effect" acceptance criterion.
     */
    @Transactional
    public void create(String recipientAccountId, String type, String message, String relatedVideoId) {
        create(recipientAccountId, type, message, relatedVideoId, null);
    }

    /**
     * As {@link #create(String, String, String, String)}, but a notification with the same
     * {@code dedupeKey} for the same recipient is created only once. The inbox claim already makes a
     * redelivered event harmless; this covers a <em>new</em> event with the same cause, such as a
     * like given, taken back and given again. The unique index behind it is the backstop for two
     * consumer threads racing on the same key: the loser fails and, on redelivery, finds the row.
     *
     * @return false when it already existed (or is muted) and nothing was created.
     */
    @Transactional
    public boolean create(
            String recipientAccountId, String type, String message, String relatedVideoId, String dedupeKey) {
        return create(recipientAccountId, type, message, relatedVideoId, dedupeKey, null, null);
    }

    /**
     * As {@link #create(String, String, String, String, String)}, for a notification about a comment.
     * A comment that folds into the one under this key is still recorded against it, so that the
     * notification stays for as long as any of them does. If that one had been withdrawn, it comes
     * back pointing at this comment, without being announced again.
     */
    @Transactional
    public boolean create(
            String recipientAccountId,
            String type,
            String message,
            String relatedVideoId,
            String dedupeKey,
            CommentReference comment) {
        return create(recipientAccountId, type, message, relatedVideoId, dedupeKey, comment, null);
    }

    /**
     * Full overload storing {@code actorId} so actor-backed social notifications can resolve the
     * actor's current name at read time and support future grouping ("A and 99 others").
     *
     * @return false when muted, retracted, or already existed under {@code dedupeKey}.
     */
    @Transactional
    public boolean create(
            String recipientAccountId,
            String type,
            String message,
            String relatedVideoId,
            String dedupeKey,
            CommentReference comment,
            String actorId) {
        UUID recipient = UUID.fromString(recipientAccountId);
        if (NotificationTypes.isMutable(type) && repository.isTypeMuted(recipient, type)) {
            return false;
        }

        UUID commentId = comment == null ? null : toUuid(comment.commentId());
        UUID parentCommentId = comment == null ? null : toUuid(comment.parentCommentId());
        if (commentId != null) {
            List<UUID> ids = distinctSortedIds(commentId, parentCommentId);
            // Serialise with retractForComment so a concurrent delete cannot slip between the
            // tombstone check and the notification insert. Bound the wait so a stuck lock holder
            // cannot pin a connection indefinitely.
            repository.setLockTimeout();
            for (UUID id : ids) {
                repository.lockComment(id);
            }
            if (repository.anyRemovedComment(ids)) {
                return false;
            }
        }

        UUID videoId = toUuid(relatedVideoId);
        UUID actor = toUuid(actorId);
        UUID notificationId;
        long aggregateVersion;
        if (dedupeKey != null) {
            notificationId = UUID.randomUUID();
            int inserted = repository.insertIfAbsent(
                    notificationId, recipient, type, message, videoId, actor, dedupeKey, commentId, Instant.now());
            if (inserted == 0) {
                if (commentId != null) {
                    repository.lockByDedupeKey(recipient, dedupeKey).ifPresent(existing -> {
                        repository.addComment(existing, commentId, parentCommentId);
                        repository.restoreRetracted(existing, commentId);
                    });
                }
                return false;
            }
            aggregateVersion = 0L;
        } else {
            NotificationEntity entity = new NotificationEntity(
                    UUID.randomUUID(),
                    recipient,
                    type,
                    message,
                    videoId,
                    null);
            entity.refersTo(commentId);
            entity.triggeredBy(actor);
            NotificationEntity saved = repository.saveAndFlush(entity);
            notificationId = saved.getNotificationId();
            aggregateVersion = saved.getAggregateVersion();
        }

        if (commentId != null) {
            repository.addComment(notificationId, commentId, parentCommentId);
        }

        var payload = new NotificationEvents.NotificationCreated(
                notificationId.toString(),
                recipient.toString(),
                type,
                message,
                videoId == null ? null : videoId.toString());

        outboxWriter.append(new EventEnvelope<>(
                UUID.randomUUID(),
                EventTypes.NOTIFICATION_CREATED,
                1,
                AggregateTypes.NOTIFICATION,
                notificationId.toString(),
                aggregateVersion,
                Instant.now(),
                PRODUCER,
                MODULE,
                MDC.get("correlationId"),
                null,
                payload));
        return true;
    }

    /**
     * Takes a removed comment, and the replies under it, off every notification. Records the removal
     * even when nothing exists yet, so a comment or reply event arriving late (after an outbox retry
     * or DLT replay) does not notify for it. One that still stands for another comment moves to it;
     * the rest are withdrawn.
     */
    @Transactional
    public void retractForComment(String commentId) {
        UUID removed = UUID.fromString(commentId);
        repository.setLockTimeout();
        repository.lockComment(removed);
        repository.recordRemovedComment(removed);
        List<UUID> affected = repository.lockAbout(removed);
        if (affected.isEmpty()) {
            return;
        }
        repository.removeComment(removed);
        repository.repointOrRetract(affected, Instant.now());
    }

    private static List<UUID> distinctSortedIds(UUID first, UUID second) {
        if (second == null || first.equals(second)) {
            return List.of(first);
        }
        return List.of(first, second).stream()
                .sorted(Comparator.comparing(UUID::toString))
                .toList();
    }

    private static UUID toUuid(String id) {
        return id == null ? null : UUID.fromString(id);
    }

    @Transactional
    public void markRead(String notificationId, String callerAccountId) {
        NotificationEntity entity = repository
                .findById(UUID.fromString(notificationId))
                .orElseThrow(() -> new NotificationExceptions.NotificationNotFound("No such notification"));
        if (!entity.getRecipientAccountId().toString().equals(callerAccountId)) {
            // Same response as a missing notification: do not confirm existence to a non-recipient.
            log.debug("Notification {} requested by non-recipient {} (recipient is {})",
                    notificationId, callerAccountId, entity.getRecipientAccountId());
            throw new NotificationExceptions.NotificationNotFound("No such notification");
        }
        entity.markRead();
        repository.saveAndFlush(entity);
    }

    /**
     * Marks every unread notification for the caller as read, in one statement.
     *
     * @return how many were actually unread, so the caller can tell "cleared 12"
     *     from "there was nothing to clear".
     */
    @Transactional
    public int markAllRead(String accountId) {
        return markAllRead(accountId, null, null);
    }

    /**
     * Marks unread notifications up to the caller's last-seen watermark so notifications arriving
     * after the list was fetched stay unread. When {@code upToCreatedAt} is null, clears all unread
     * rows (backward-compatible behavior).
     */
    @Transactional
    public int markAllRead(String accountId, Instant upToCreatedAt, UUID upToNotificationId) {
        if (upToCreatedAt == null && upToNotificationId != null) {
            throw new NotificationExceptions.InvalidRequest("upToNotificationId requires upToCreatedAt");
        }
        UUID recipient = UUID.fromString(accountId);
        Instant now = Instant.now();
        if (upToCreatedAt == null) {
            return repository.markAllRead(recipient, now);
        }
        if (upToNotificationId == null) {
            return repository.markAllReadUpTo(recipient, upToCreatedAt, now);
        }
        return repository.markAllReadUpToPosition(recipient, upToCreatedAt, upToNotificationId, now);
    }

    /** Returns the caller's preference for every user-mutable notification type. */
    @Transactional(readOnly = true)
    public List<PreferenceView> listPreferences(String accountId) {
        Set<String> muted = new HashSet<>(repository.findMutedTypes(UUID.fromString(accountId)));
        return NotificationTypes.MUTABLE_TYPES.stream()
                .map(type -> new PreferenceView(type, !muted.contains(type)))
                .toList();
    }

    /** Enables or mutes one user-mutable social notification type for the caller. */
    @Transactional
    public List<PreferenceView> setPreference(String accountId, String type, boolean enabled) {
        if (!NotificationTypes.isMutable(type)) {
            throw new NotificationExceptions.InvalidRequest("Unsupported notification preference type: " + type);
        }
        repository.setTypeMuted(UUID.fromString(accountId), type, !enabled, Instant.now());
        return listPreferences(accountId);
    }

    /** Default page size; the client may ask for less, never for more. */
    public static final int PAGE_SIZE = 30;
    public static final int MAX_PAGE_SIZE = 100;

    /**
     * One page of the caller's notifications, newest first, plus the unread total
     * across all of them. Actor names are batch-resolved at read time so renames
     * and locked/deleted accounts are reflected immediately.
     */
    @Transactional(readOnly = true)
    public NotificationPage listForRecipient(String accountId, String cursor, int limit) {
        UUID recipient = UUID.fromString(accountId);
        int size = limit <= 0 ? PAGE_SIZE : Math.min(limit, MAX_PAGE_SIZE);
        // One extra row answers "is there another page?" without a count query.
        Pageable window = PageRequest.of(0, size + 1);

        NotificationCursors.Position position = NotificationCursors.decode(cursor);
        List<NotificationEntity> rows = position == null
                ? repository.findByRecipientAccountIdAndRetractedAtIsNullOrderByCreatedAtDescNotificationIdDesc(recipient, window)
                : repository.findPageAfter(recipient, position.createdAt(), position.id(), window);

        boolean more = rows.size() > size;
        List<NotificationEntity> page = more ? rows.subList(0, size) : rows;
        String next = more && !page.isEmpty()
                ? NotificationCursors.encode(
                        page.get(page.size() - 1).getCreatedAt(), page.get(page.size() - 1).getNotificationId())
                : null;

        List<String> actorIds = page.stream()
                .map(NotificationEntity::getActorId)
                .filter(Objects::nonNull)
                .map(UUID::toString)
                .distinct()
                .toList();
        Map<String, AccountView> actors = actorIds.isEmpty() ? Map.of() : accountDirectory.findAll(actorIds);

        return new NotificationPage(
                page.stream().map(e -> toView(e, actors)).toList(),
                next,
                repository.countByRecipientAccountIdAndReadIsFalseAndRetractedAtIsNull(recipient));
    }

    private static NotificationView toView(NotificationEntity e, Map<String, AccountView> actors) {
        String actorId = e.getActorId() == null ? null : e.getActorId().toString();
        String actorDisplayName = null;
        String message = e.getMessage();
        if (actorId != null) {
            AccountView actor = actors.get(actorId);
            if (actor != null && actor.isEligible()) {
                actorDisplayName = actor.displayName();
            }
            String rendered = NotificationTypes.renderActorMessage(e.getType(), actorDisplayName);
            if (rendered != null) {
                message = rendered;
            }
        }
        return new NotificationView(
                e.getNotificationId().toString(),
                e.getType(),
                message,
                e.getRelatedVideoId() == null ? null : e.getRelatedVideoId().toString(),
                e.isRead(),
                e.getCreatedAt(),
                e.getRelatedCommentId() == null ? null : e.getRelatedCommentId().toString(),
                actorId,
                actorDisplayName);
    }

    /** One page, the cursor that continues it, and the account-wide unread total. */
    public record NotificationPage(List<NotificationView> items, String nextCursor, long unreadCount) {}

    /** Whether a user-mutable notification type is currently enabled for the recipient. */
    public record PreferenceView(String type, boolean enabled) {}
}
