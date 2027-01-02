package com.shortvideo.notification.domain;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shortvideo.shared.events.EventEnvelope;
import com.shortvideo.shared.events.EventTypes;
import com.shortvideo.shared.inbox.InboxGuard;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SocialNotificationListenerTest {

    private final InboxGuard inbox = mock(InboxGuard.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
            .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private final SocialNotificationListener listener =
            new SocialNotificationListener(inbox, notifications, mapper);

    private String event(String type, Map<String, Object> payload) throws Exception {
        return mapper.writeValueAsString(new EventEnvelope<>(
                UUID.randomUUID(), type, 1, "SOCIAL", UUID.randomUUID().toString(), 1L, Instant.now(), "p", "m", "c", null, payload));
    }

    /** Like, unlike, like: three events, two of which are "a like"; the creator hears once. */
    @Test
    void aLikeNamesItsLikerAndVideoSoTheSamePersonLikingAgainIsTheSameNotification() throws Exception {
        when(inbox.claim(anyString(), any())).thenReturn(true);
        Map<String, Object> liked = Map.of("videoId", "v1", "likerId", "l1", "videoOwnerId", "o1");

        listener.onSocialEvent(event(EventTypes.SOCIAL_VIDEO_LIKED, liked));
        listener.onSocialEvent(event(EventTypes.SOCIAL_VIDEO_LIKED, liked));

        verify(notifications, org.mockito.Mockito.times(2))
                .create(
                        eq("o1"),
                        eq("NEW_LIKE"),
                        eq("Someone liked your video."),
                        eq("v1"),
                        eq("like:l1:v1"),
                        eq(null),
                        eq("l1"));
    }

    @Test
    void aDifferentLikerOrVideoIsADifferentKey() throws Exception {
        when(inbox.claim(anyString(), any())).thenReturn(true);

        listener.onSocialEvent(event(
                EventTypes.SOCIAL_VIDEO_LIKED, Map.of("videoId", "v1", "likerId", "l2", "videoOwnerId", "o1")));
        listener.onSocialEvent(event(
                EventTypes.SOCIAL_VIDEO_LIKED, Map.of("videoId", "v2", "likerId", "l1", "videoOwnerId", "o1")));

        verify(notifications).create(
                eq("o1"), eq("NEW_LIKE"), eq("Someone liked your video."), eq("v1"), eq("like:l2:v1"), eq(null), eq("l2"));
        verify(notifications).create(
                eq("o1"), eq("NEW_LIKE"), eq("Someone liked your video."), eq("v2"), eq("like:l1:v2"), eq(null), eq("l1"));
    }

    /** Follow, unfollow, follow: two follow events from the same person produce the same key. */
    @Test
    void aFollowNamesItsFollowerSoFollowingAgainIsTheSameNotification() throws Exception {
        when(inbox.claim(anyString(), any())).thenReturn(true);
        Map<String, Object> followed = Map.of("followerId", "f1", "followeeId", "c1");

        listener.onSocialEvent(event(EventTypes.SOCIAL_CREATOR_FOLLOWED, followed));
        listener.onSocialEvent(event(EventTypes.SOCIAL_CREATOR_FOLLOWED, followed));

        verify(notifications, org.mockito.Mockito.times(2))
                .create(
                        eq("c1"),
                        eq("NEW_FOLLOWER"),
                        eq("Someone followed you."),
                        eq(null),
                        eq("follow:f1"),
                        eq(null),
                        eq("f1"));
    }

    @Test
    void aDifferentFollowerOrFolloweeIsNotMerged() throws Exception {
        when(inbox.claim(anyString(), any())).thenReturn(true);

        listener.onSocialEvent(event(EventTypes.SOCIAL_CREATOR_FOLLOWED, Map.of("followerId", "f2", "followeeId", "c1")));
        listener.onSocialEvent(event(EventTypes.SOCIAL_CREATOR_FOLLOWED, Map.of("followerId", "f1", "followeeId", "c2")));

        verify(notifications).create(
                eq("c1"), eq("NEW_FOLLOWER"), eq("Someone followed you."), eq(null), eq("follow:f2"), eq(null), eq("f2"));
        verify(notifications).create(
                eq("c2"), eq("NEW_FOLLOWER"), eq("Someone followed you."), eq(null), eq("follow:f1"), eq(null), eq("f1"));
    }

    private String eventAt(String type, Instant at, Map<String, Object> payload) throws Exception {
        return mapper.writeValueAsString(new EventEnvelope<>(
                UUID.randomUUID(), type, 1, "SOCIAL", UUID.randomUUID().toString(), 1L, at, "p", "m", "c", null, payload));
    }

    /** A burst of comments from one person is one notification: same key inside the hour. */
    @Test
    void commentsFromOnePersonOnOneVideoInTheSameHourShareAKey() throws Exception {
        when(inbox.claim(anyString(), any())).thenReturn(true);
        Instant t = Instant.parse("2026-12-19T10:05:00Z");
        Map<String, Object> commented = Map.of("videoId", "v1", "commenterId", "c1", "videoOwnerId", "o1");
        String key = "comment:c1:v1:" + t.getEpochSecond() / 3600;

        listener.onSocialEvent(eventAt(EventTypes.SOCIAL_VIDEO_COMMENTED, t, commented));
        listener.onSocialEvent(eventAt(EventTypes.SOCIAL_VIDEO_COMMENTED, t.plusSeconds(600), commented));

        verify(notifications, org.mockito.Mockito.times(2))
                .create(eq("o1"), eq("NEW_COMMENT"), eq("Someone commented on your video."), eq("v1"), eq(key), any(), eq("c1"));
    }

    @Test
    void aCommentInALaterHourOrFromSomeoneElseGetsItsOwnKey() throws Exception {
        when(inbox.claim(anyString(), any())).thenReturn(true);
        Instant t = Instant.parse("2026-12-19T10:55:00Z");

        listener.onSocialEvent(eventAt(
                EventTypes.SOCIAL_VIDEO_COMMENTED, t,
                Map.of("videoId", "v1", "commenterId", "c1", "videoOwnerId", "o1")));
        listener.onSocialEvent(eventAt(
                EventTypes.SOCIAL_VIDEO_COMMENTED, t.plusSeconds(600),
                Map.of("videoId", "v1", "commenterId", "c1", "videoOwnerId", "o1")));
        listener.onSocialEvent(eventAt(
                EventTypes.SOCIAL_VIDEO_COMMENTED, t,
                Map.of("videoId", "v1", "commenterId", "c2", "videoOwnerId", "o1")));

        long hour = t.getEpochSecond() / 3600;
        verify(notifications).create(
                eq("o1"), eq("NEW_COMMENT"), eq("Someone commented on your video."), eq("v1"), eq("comment:c1:v1:" + hour), any(), eq("c1"));
        verify(notifications).create(
                eq("o1"), eq("NEW_COMMENT"), eq("Someone commented on your video."), eq("v1"), eq("comment:c1:v1:" + (hour + 1)), any(), eq("c1"));
        verify(notifications).create(
                eq("o1"), eq("NEW_COMMENT"), eq("Someone commented on your video."), eq("v1"), eq("comment:c2:v1:" + hour), any(), eq("c2"));
    }

    @Test
    void aRemovedCommentWithdrawsItsNotifications() throws Exception {
        when(inbox.claim(anyString(), any())).thenReturn(true);

        listener.onSocialEvent(event(EventTypes.SOCIAL_COMMENT_DELETED, Map.of("videoId", "v1", "commentId", "c9")));

        verify(notifications).retractForComment("c9");
    }

    @Test
    void repliesAreKeyedByReplierAndTheCommentTheyAnswer() throws Exception {
        when(inbox.claim(anyString(), any())).thenReturn(true);
        Instant t = Instant.parse("2026-12-19T10:05:00Z");

        listener.onSocialEvent(eventAt(
                EventTypes.SOCIAL_COMMENT_REPLIED, t,
                Map.of("videoId", "v1", "replierId", "r1", "parentAuthorId", "a1", "parentCommentId", "pc1")));

        verify(notifications).create(
                eq("a1"), eq("COMMENT_REPLY"), eq("Someone replied to your comment."), eq("v1"),
                eq("reply:r1:pc1:" + t.getEpochSecond() / 3600),
                eq(new CommentReference(null, "pc1")),
                eq("r1"));
    }

    @Test
    void aMentionNotifiesEveryoneNamedExceptTheAuthorAndWhoeverAlreadyHears() throws Exception {
        when(inbox.claim(anyString(), any())).thenReturn(true);
        Instant t = Instant.parse("2026-12-19T10:05:00Z");

        listener.onSocialEvent(eventAt(
                EventTypes.SOCIAL_COMMENT_REPLIED, t,
                Map.of("videoId", "v1", "replierId", "r1", "parentAuthorId", "a1", "parentCommentId", "pc1",
                        "commentId", "c1", "mentionedAccountIds", List.of("r1", "a1", "m1"))));

        verify(notifications).create(
                eq("m1"), eq("COMMENT_MENTION"), eq("Someone mentioned you in a comment."), eq("v1"),
                eq("mention:r1:v1:" + t.getEpochSecond() / 3600), eq(new CommentReference("c1", "pc1")), eq("r1"));
        verify(notifications, never()).create(eq("r1"), anyString(), anyString(), anyString(), anyString(), any(), anyString());
        verify(notifications, never())
                .create(eq("a1"), eq("COMMENT_MENTION"), anyString(), anyString(), anyString(), any(), anyString());
    }

    @Test
    void theVideoOwnerNamedInACommentOnTheirVideoHearsOfItOnce() throws Exception {
        when(inbox.claim(anyString(), any())).thenReturn(true);

        listener.onSocialEvent(event(
                EventTypes.SOCIAL_VIDEO_COMMENTED,
                Map.of("videoId", "v1", "commenterId", "c1", "videoOwnerId", "o1", "commentId", "cm1",
                        "mentionedAccountIds", List.of("o1"))));

        verify(notifications).create(
                eq("o1"), eq("NEW_COMMENT"), eq("Someone commented on your video."), eq("v1"), anyString(), any(), eq("c1"));
        verify(notifications, never())
                .create(anyString(), eq("COMMENT_MENTION"), anyString(), anyString(), anyString(), any(), anyString());
    }
}
