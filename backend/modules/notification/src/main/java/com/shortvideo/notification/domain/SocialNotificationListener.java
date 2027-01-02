package com.shortvideo.notification.domain;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shortvideo.shared.events.EnvelopeCodec;
import com.shortvideo.shared.events.EventEnvelope;
import com.shortvideo.shared.events.EventTypes;
import com.shortvideo.shared.events.Topics;
import com.shortvideo.shared.inbox.InboxGuard;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Notifies people of new likes, comments, replies, mentions and followers (brief section 20, Milestone 7). */
@Component
class SocialNotificationListener {

    private static final String CONSUMER = "notification-social-listener";
    private static final Logger log = LoggerFactory.getLogger(SocialNotificationListener.class);

    private final InboxGuard inbox;
    private final NotificationService notificationService;
    private final ObjectMapper objectMapper;

    SocialNotificationListener(
            InboxGuard inbox, NotificationService notificationService, ObjectMapper objectMapper) {
        this.inbox = inbox;
        this.notificationService = notificationService;
        this.objectMapper = objectMapper;
    }

    // The topic has three partitions and carries the platform's highest-volume events (likes,
    // comments, follows), so this is the one listener given a thread per partition. Records
    // with the same key share a partition, so per-key order is unchanged. Not applied to the
    // others: each extra thread competes for the database connection pool.
    @KafkaListener(topics = Topics.SOCIAL_EVENTS, groupId = "notification-social-listener", concurrency = "3")
    @Transactional
    public void onSocialEvent(String payload) {
        try {
            EventEnvelope<Map<String, Object>> envelope = EnvelopeCodec.decode(objectMapper, payload);
            // A count delta is emitted for every like and comment and means nothing to a
            // notification. Skipped before the claim, so it does not also cost an inbox row.
            if (EventTypes.SOCIAL_VIDEO_ENGAGEMENT_CHANGED.equals(envelope.eventType())) {
                return;
            }
            if (!inbox.claim(CONSUMER, envelope.eventId())) {
                return;
            }
            Map<String, Object> p = envelope.payload();
            switch (envelope.eventType()) {
                case EventTypes.SOCIAL_VIDEO_COMMENTED -> {
                    String commenterId = (String) p.get("commenterId");
                    String videoOwnerId = (String) p.get("videoOwnerId");
                    if (!commenterId.equals(videoOwnerId)) { // no self-notification for commenting on your own video
                        String videoId = (String) p.get("videoId");
                        notificationService.create(
                                videoOwnerId,
                                NotificationTypes.NEW_COMMENT,
                                NotificationTypes.fallbackMessage(NotificationTypes.NEW_COMMENT),
                                videoId,
                                burstKey("comment", commenterId, videoId, envelope),
                                new CommentReference((String) p.get("commentId"), null),
                                commenterId);
                    }
                    notifyMentioned(envelope, commenterId, videoOwnerId, null);
                }
                case EventTypes.SOCIAL_COMMENT_REPLIED -> {
                    String replierId = (String) p.get("replierId");
                    String parentAuthorId = (String) p.get("parentAuthorId");
                    // Replying to yourself is not news to you.
                    if (!replierId.equals(parentAuthorId)) {
                        notificationService.create(
                                parentAuthorId,
                                NotificationTypes.COMMENT_REPLY,
                                NotificationTypes.fallbackMessage(NotificationTypes.COMMENT_REPLY),
                                (String) p.get("videoId"),
                                burstKey("reply", replierId, (String) p.get("parentCommentId"), envelope),
                                new CommentReference(
                                        (String) p.get("commentId"), (String) p.get("parentCommentId")),
                                replierId);
                    }
                    notifyMentioned(envelope, replierId, parentAuthorId, (String) p.get("parentCommentId"));
                }
                case EventTypes.SOCIAL_COMMENT_DELETED ->
                    notificationService.retractForComment((String) p.get("commentId"));
                case EventTypes.SOCIAL_VIDEO_LIKED -> {
                    // The producer drops self-likes and repeat likes, but a like that is taken back
                    // and given again is a new event each time. One person liking one video is one
                    // notification, however many times they do it.
                    String likerId = (String) p.get("likerId");
                    String videoId = (String) p.get("videoId");
                    notificationService.create(
                            (String) p.get("videoOwnerId"),
                            NotificationTypes.NEW_LIKE,
                            NotificationTypes.fallbackMessage(NotificationTypes.NEW_LIKE),
                            videoId,
                            "like:" + likerId + ":" + videoId,
                            null,
                            likerId);
                }
                case EventTypes.SOCIAL_CREATOR_FOLLOWED -> {
                    // The producer drops self-follows and repeat follows, but a follow taken back
                    // and given again is a new event each time. One person following a creator is
                    // one notification, however many times they do it.
                    String followerId = (String) p.get("followerId");
                    notificationService.create(
                            (String) p.get("followeeId"),
                            NotificationTypes.NEW_FOLLOWER,
                            NotificationTypes.fallbackMessage(NotificationTypes.NEW_FOLLOWER),
                            null,
                            "follow:" + followerId,
                            null,
                            followerId);
                }
                default -> { /* not relevant to notifications */ }
            }
        } catch (Exception e) {
            log.warn("Failed to apply social event to notifications; will retry on redelivery", e);
            throw new RuntimeException(e);
        }
    }

    /**
     * Tells each person named in a comment or reply. The author is skipped, and so is
     * {@code alreadyNotified}, who hears of the same comment as a comment on their video or a reply
     * to theirs. An event written before mentions were carried has none.
     */
    private void notifyMentioned(
            EventEnvelope<Map<String, Object>> envelope,
            String authorId,
            String alreadyNotified,
            String parentCommentId) {
        Map<String, Object> p = envelope.payload();
        if (!(p.get("mentionedAccountIds") instanceof List<?> mentioned)) {
            return;
        }
        String videoId = (String) p.get("videoId");
        for (Object id : mentioned) {
            String recipientId = (String) id;
            if (recipientId.equals(authorId) || recipientId.equals(alreadyNotified)) {
                continue;
            }
            notificationService.create(
                    recipientId,
                    NotificationTypes.COMMENT_MENTION,
                    NotificationTypes.fallbackMessage(NotificationTypes.COMMENT_MENTION),
                    videoId,
                    burstKey("mention", authorId, videoId, envelope),
                    new CommentReference((String) p.get("commentId"), parentCommentId),
                    authorId);
        }
    }

    /**
     * Unlike a like, every comment is a genuinely new thing, so the key cannot be "the same cause".
     * It is "the same person, on the same thing, within the same hour" instead: one account may post
     * thirty comments in ten minutes, and the creator should not get thirty notifications (and thirty
     * outbox rows behind them) for one person's burst. The bucket comes from the event's own
     * timestamp, not the clock, so a redelivery lands in the same bucket as the original.
     */
    private static String burstKey(String kind, String actorId, String targetId, EventEnvelope<?> envelope) {
        long hour = envelope.occurredAt().getEpochSecond() / 3600;
        return kind + ":" + actorId + ":" + targetId + ":" + hour;
    }
}
