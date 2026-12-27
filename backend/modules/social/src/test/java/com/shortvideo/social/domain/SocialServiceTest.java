package com.shortvideo.social.domain;

import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.shortvideo.account.api.AccountDirectory;
import com.shortvideo.account.api.AccountState;
import com.shortvideo.account.api.AccountView;
import com.shortvideo.eligibility.api.AccountEligibilityView;
import com.shortvideo.eligibility.api.EligibilityDirectory;
import com.shortvideo.eligibility.api.VideoEligibilityView;
import com.shortvideo.shared.events.EventEnvelope;
import com.shortvideo.shared.events.EventTypes;
import com.shortvideo.shared.outbox.OutboxWriter;
import com.shortvideo.shared.revocation.DurableRevocationReader;
import com.shortvideo.shared.revocation.RevocationSubject;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Existence non-disclosure: a suspended (or otherwise ineligible) account must
 * answer exactly like an account id that was never registered at all, both for
 * a profile lookup and for a follow attempt — reporting the real state is the
 * one place this used to leak who had been actioned.
 */
class SocialServiceTest {

    private static AccountView accountInState(String accountId, AccountState state) {
        return new AccountView(accountId, "Some Name", "handle", null, state, 1L, Instant.now());
    }

    @Test
    void profileForNonActiveAndUnknownAccountProduceTheIdenticalNotFoundResponse() {
        AccountDirectory accountDirectory = mock(AccountDirectory.class);
        SocialService service = new SocialService(null, null, accountDirectory, null, null, mock(SocialWriteRateLimiter.class), mock(DurableRevocationReader.class), TransactionOperations.withoutTransaction(), mock(com.shortvideo.shared.audit.AdminActionRecorder.class), new io.micrometer.core.instrument.simple.SimpleMeterRegistry());

        String unknownId = UUID.randomUUID().toString();
        when(accountDirectory.find(unknownId)).thenReturn(Optional.empty());
        Throwable unknown = catchThrowable(() -> service.profile(unknownId, null));
        assertThat(unknown).isInstanceOf(SocialExceptions.CreatorNotFound.class);

        for (AccountState state : List.of(AccountState.RESTRICTED, AccountState.SUSPENDED, AccountState.DELETED)) {
            String nonActiveId = UUID.randomUUID().toString();
            when(accountDirectory.find(nonActiveId)).thenReturn(Optional.of(accountInState(nonActiveId, state)));

            Throwable refused = catchThrowable(() -> service.profile(nonActiveId, null));

            assertThat(refused).as("state=%s", state).isInstanceOf(SocialExceptions.CreatorNotFound.class);
            assertThat(refused.getMessage()).as("state=%s", state).isEqualTo(unknown.getMessage());
        }
    }

    @Test
    void followOfNonActiveAndUnknownAccountProduceTheIdenticalNotFoundResponse() {
        AccountDirectory accountDirectory = mock(AccountDirectory.class);
        SocialService service = new SocialService(null, null, accountDirectory, null, null, mock(SocialWriteRateLimiter.class), mock(DurableRevocationReader.class), TransactionOperations.withoutTransaction(), mock(com.shortvideo.shared.audit.AdminActionRecorder.class), new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        String followerId = UUID.randomUUID().toString();

        String unknownId = UUID.randomUUID().toString();
        when(accountDirectory.find(unknownId)).thenReturn(Optional.empty());
        Throwable unknown = catchThrowable(() -> service.follow(followerId, unknownId));
        assertThat(unknown).isInstanceOf(SocialExceptions.CreatorNotFound.class);

        for (AccountState state : List.of(AccountState.RESTRICTED, AccountState.SUSPENDED, AccountState.DELETED)) {
            String nonActiveId = UUID.randomUUID().toString();
            when(accountDirectory.find(nonActiveId)).thenReturn(Optional.of(accountInState(nonActiveId, state)));

            Throwable refused = catchThrowable(() -> service.follow(followerId, nonActiveId));

            assertThat(refused).as("state=%s", state).isInstanceOf(SocialExceptions.CreatorNotFound.class);
            assertThat(refused.getMessage()).as("state=%s", state).isEqualTo(unknown.getMessage());
        }
    }

    private static AccountView activeAccount(String accountId) {
        return new AccountView(accountId, "Some Name", "handle", null, AccountState.ACTIVE, 1L, Instant.now());
    }

    @Test
    void selfFollowIsRefusedWithoutTouchingRateLimiterDatabaseOrOutbox() {
        SocialRepository repo = mock(SocialRepository.class);
        AccountDirectory accountDirectory = mock(AccountDirectory.class);
        OutboxWriter outboxWriter = mock(OutboxWriter.class);
        SocialWriteRateLimiter rateLimiter = mock(SocialWriteRateLimiter.class);
        SocialService svc = new SocialService(
                repo, null, accountDirectory, outboxWriter, null, rateLimiter,
                mock(DurableRevocationReader.class), TransactionOperations.withoutTransaction(),
                mock(com.shortvideo.shared.audit.AdminActionRecorder.class),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        String accountId = UUID.randomUUID().toString();

        assertThat(catchThrowable(() -> svc.follow(accountId, accountId)))
                .isInstanceOf(SocialExceptions.CannotFollowSelf.class);
        org.mockito.Mockito.verifyNoInteractions(rateLimiter, accountDirectory, repo, outboxWriter);
    }

    @Test
    void aNewFollowEmitsCreatorFollowedEvent() {
        SocialRepository repo = mock(SocialRepository.class);
        AccountDirectory accountDirectory = mock(AccountDirectory.class);
        OutboxWriter outboxWriter = mock(OutboxWriter.class);
        SocialService svc = new SocialService(
                repo, null, accountDirectory, outboxWriter, null, mock(SocialWriteRateLimiter.class),
                mock(DurableRevocationReader.class), TransactionOperations.withoutTransaction(),
                mock(com.shortvideo.shared.audit.AdminActionRecorder.class),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        String followerId = UUID.randomUUID().toString();
        String followeeId = UUID.randomUUID().toString();
        when(accountDirectory.find(followeeId)).thenReturn(Optional.of(activeAccount(followeeId)));
        when(repo.follow(followerId, followeeId)).thenReturn(true);

        svc.follow(followerId, followeeId);

        ArgumentCaptor<EventEnvelope<?>> event = ArgumentCaptor.captor();
        verify(outboxWriter).append(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo(EventTypes.SOCIAL_CREATOR_FOLLOWED);
        assertThat(event.getValue().payload()).isEqualTo(new SocialEvents.CreatorFollowed(followerId, followeeId));
    }

    @Test
    void aRepeatedFollowEmitsNothing() {
        SocialRepository repo = mock(SocialRepository.class);
        AccountDirectory accountDirectory = mock(AccountDirectory.class);
        OutboxWriter outboxWriter = mock(OutboxWriter.class);
        SocialService svc = new SocialService(
                repo, null, accountDirectory, outboxWriter, null, mock(SocialWriteRateLimiter.class),
                mock(DurableRevocationReader.class), TransactionOperations.withoutTransaction(),
                mock(com.shortvideo.shared.audit.AdminActionRecorder.class),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        String followerId = UUID.randomUUID().toString();
        String followeeId = UUID.randomUUID().toString();
        when(accountDirectory.find(followeeId)).thenReturn(Optional.of(activeAccount(followeeId)));
        when(repo.follow(followerId, followeeId)).thenReturn(false);

        svc.follow(followerId, followeeId);

        org.mockito.Mockito.verifyNoInteractions(outboxWriter);
    }

    @Test
    void bothReplayCountersExistAtZeroBeforeAnyReplay() {
        var meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();

        new SocialService(null, null, null, null, null, null, null, null, mock(com.shortvideo.shared.audit.AdminActionRecorder.class), meters);

        for (String kind : List.of("comment", "reply")) {
            assertThat(meters.get("social.comment.replayed").tag("kind", kind).counter().count())
                    .isZero();
        }
    }

    private static VideoEligibilityView eligibleVideo(String videoId, String creatorId) {
        return new VideoEligibilityView(
                videoId, creatorId, "title", "description", "READY", 1, "DURABLE", "APPROVED", "PUBLISHED", false,
                "READY", "CLEARED", true, 1, 1, 1, 1, Instant.now());
    }

    /**
     * Mentions are resolved to account ids when the comment is written, not
     * re-parsed from the stored text later — that is what keeps an old mention
     * pointing at the same person after they rename or lose the handle.
     */
    @Test
    void commentResolvesAtHandleMentionsToAccountIdsAtWriteTime() {
        SocialRepository repository = mock(SocialRepository.class);
        EligibilityDirectory eligibilityDirectory = mock(EligibilityDirectory.class);
        AccountDirectory accountDirectory = mock(AccountDirectory.class);
        OutboxWriter outboxWriter = mock(OutboxWriter.class);
        SocialService service = new SocialService(repository, eligibilityDirectory, accountDirectory, outboxWriter, mock(CommentRateLimiter.class), mock(SocialWriteRateLimiter.class), mock(DurableRevocationReader.class), TransactionOperations.withoutTransaction(), mock(com.shortvideo.shared.audit.AdminActionRecorder.class), new io.micrometer.core.instrument.simple.SimpleMeterRegistry());

        String videoId = UUID.randomUUID().toString();
        String creatorId = UUID.randomUUID().toString();
        String commenterId = UUID.randomUUID().toString();
        String mentionedId = UUID.randomUUID().toString();

        when(eligibilityDirectory.findVideoEligibility(videoId))
                .thenReturn(Optional.of(eligibleVideo(videoId, creatorId)));
        when(eligibilityDirectory.findAccountEligibility(creatorId))
                .thenReturn(Optional.of(new AccountEligibilityView(creatorId, "ACTIVE", true, 1L, Instant.now())));
        when(accountDirectory.findAllByHandle(Set.of("dat")))
                .thenReturn(Map.of(
                        "dat", new AccountView(mentionedId, "Dat", "dat", null, AccountState.ACTIVE, 1L, Instant.now())));
        when(repository.addComment(eq(videoId), eq(commenterId), anyString(), isNull(), any(), eq(false)))
                .thenAnswer(invocation -> new CommentView(
                        UUID.randomUUID().toString(),
                        videoId,
                        commenterId,
                        invocation.getArgument(2),
                        Instant.now(),
                        null,
                        0,
                        List.copyOf(invocation.getArgument(4))));

        CommentView comment = service.comment(videoId, commenterId, "cam on @dat nhe!");

        assertThat(comment.mentions()).containsExactly(new CommentMention("dat", mentionedId));
        ArgumentCaptor<EventEnvelope<?>> events = ArgumentCaptor.captor();
        verify(outboxWriter, atLeastOnce()).append(events.capture());
        assertThat(events.getAllValues())
                .filteredOn(e -> e.eventType().equals(EventTypes.SOCIAL_VIDEO_COMMENTED))
                .extracting(e -> ((SocialEvents.VideoCommented) e.payload()).mentionedAccountIds())
                .containsExactly(List.of(mentionedId));
    }

    /** A mention that resolves to nobody is dropped rather than failing the comment. */
    @Test
    void commentWithAnUnknownHandleIsPostedWithNoMention() {
        SocialRepository repository = mock(SocialRepository.class);
        EligibilityDirectory eligibilityDirectory = mock(EligibilityDirectory.class);
        AccountDirectory accountDirectory = mock(AccountDirectory.class);
        OutboxWriter outboxWriter = mock(OutboxWriter.class);
        SocialService service = new SocialService(repository, eligibilityDirectory, accountDirectory, outboxWriter, mock(CommentRateLimiter.class), mock(SocialWriteRateLimiter.class), mock(DurableRevocationReader.class), TransactionOperations.withoutTransaction(), mock(com.shortvideo.shared.audit.AdminActionRecorder.class), new io.micrometer.core.instrument.simple.SimpleMeterRegistry());

        String videoId = UUID.randomUUID().toString();
        String creatorId = UUID.randomUUID().toString();
        String commenterId = UUID.randomUUID().toString();

        when(eligibilityDirectory.findVideoEligibility(videoId))
                .thenReturn(Optional.of(eligibleVideo(videoId, creatorId)));
        when(eligibilityDirectory.findAccountEligibility(creatorId))
                .thenReturn(Optional.of(new AccountEligibilityView(creatorId, "ACTIVE", true, 1L, Instant.now())));
        when(accountDirectory.findAllByHandle(Set.of("nobody"))).thenReturn(Map.of());
        when(repository.addComment(eq(videoId), eq(commenterId), anyString(), isNull(), any(), eq(false)))
                .thenAnswer(invocation -> new CommentView(
                        UUID.randomUUID().toString(),
                        videoId,
                        commenterId,
                        invocation.getArgument(2),
                        Instant.now(),
                        null,
                        0,
                        List.copyOf(invocation.getArgument(4))));

        CommentView comment = service.comment(videoId, commenterId, "hey @nobody");

        assertThat(comment.mentions()).isEmpty();
    }

    // --- the like and comment totals the feed ranks on are fed by one delta event per change

    private final SocialRepository repository = mock(SocialRepository.class);
    private final EligibilityDirectory eligibility = mock(EligibilityDirectory.class);
    private final OutboxWriter outbox = mock(OutboxWriter.class);
    private final DurableRevocationReader revocations = mock(DurableRevocationReader.class);
    private final SocialService service = new SocialService(repository, eligibility, mock(AccountDirectory.class), outbox, mock(CommentRateLimiter.class), mock(SocialWriteRateLimiter.class), revocations, TransactionOperations.withoutTransaction(), mock(com.shortvideo.shared.audit.AdminActionRecorder.class), new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    private final String videoId = UUID.randomUUID().toString();
    private final String ownerId = UUID.randomUUID().toString();
    private final String viewerId = UUID.randomUUID().toString();

    private void videoIsEligible() {
        when(eligibility.findVideoEligibility(videoId)).thenReturn(Optional.of(eligibleVideo(videoId, ownerId)));
        creatorIs("ACTIVE", true);
    }

    private void creatorIs(String state, boolean eligible) {
        when(eligibility.findAccountEligibility(ownerId))
                .thenReturn(Optional.of(new AccountEligibilityView(ownerId, state, eligible, 1L, Instant.now())));
    }

    /**
     * Suspending an account updates only the account projection; the creator's video rows keep
     * {@code isVideoEligible = true}. Playback checks both, so a social write must too, or a
     * suspended creator's videos go on collecting likes, comments and notifications.
     */
    @Test
    void aSuspendedCreatorsVideoCannotBeLikedCommentedSharedOrViewed() {
        videoIsEligible();
        creatorIs("SUSPENDED", false);

        for (Runnable action : List.<Runnable>of(
                () -> service.like(videoId, viewerId),
                () -> service.comment(videoId, viewerId, "hi"),
                () -> service.share(videoId, viewerId),
                () -> service.recordView(videoId, viewerId, 1000, false))) {
            assertThat(catchThrowable(action::run)).isInstanceOf(SocialExceptions.VideoNotEligible.class);
        }
        verify(repository, never()).like(any(), any());
        verify(outbox, never()).append(any());
    }

    /**
     * The eligibility projection is fed by events and trails a takedown; the revocation record is
     * written with it. Feed, search and the media gateway all ask for it, so a removed video (or a
     * revoked creator) must stop taking engagement and stop answering counts here too, even while
     * the projection still says it is eligible.
     */
    @Test
    void aRevokedVideoOrCreatorCannotBeLikedCommentedSharedViewedOrCounted() {
        for (RevocationSubject subject : List.of(RevocationSubject.VIDEO, RevocationSubject.ACCOUNT)) {
            videoIsEligible();
            when(revocations.isActive(any(), anyString())).thenReturn(false);
            when(revocations.isActive(eq(subject), anyString())).thenReturn(true);

            for (Runnable action : List.<Runnable>of(
                    () -> service.like(videoId, viewerId),
                    () -> service.comment(videoId, viewerId, "hi"),
                    () -> service.share(videoId, viewerId),
                    () -> service.recordView(videoId, viewerId, 1000, false),
                    () -> service.videoCounts(videoId, viewerId))) {
                assertThat(catchThrowable(action::run))
                        .as("revoked %s", subject)
                        .isInstanceOf(SocialExceptions.VideoNotEligible.class);
            }
        }
        verify(repository, never()).like(any(), any());
        verify(repository, never()).countsForDisplay(any());
        verify(outbox, never()).append(any());
    }

    @Test
    void anUnlikeStillWorksOnARevokedVideo() {
        videoIsEligible();
        when(revocations.isActive(any(), anyString())).thenReturn(true);
        when(repository.unlike(videoId, viewerId)).thenReturn(true);

        service.unlike(videoId, viewerId);

        assertThat(emitted()).hasSize(1);
    }

    @Test
    void aCreatorWithNoAccountProjectionRowIsTreatedAsNotEligible() {
        when(eligibility.findVideoEligibility(videoId)).thenReturn(Optional.of(eligibleVideo(videoId, ownerId)));
        when(eligibility.findAccountEligibility(ownerId)).thenReturn(Optional.empty());

        assertThat(catchThrowable(() -> service.like(videoId, viewerId)))
                .isInstanceOf(SocialExceptions.VideoNotEligible.class);
    }

    @Test
    void anUnlikeStillWorksWhenTheCreatorIsSuspended() {
        videoIsEligible();
        creatorIs("SUSPENDED", false);
        when(repository.unlike(videoId, viewerId)).thenReturn(true);

        service.unlike(videoId, viewerId);

        assertThat(emitted()).hasSize(1);
    }

    /** What the service wrote to the outbox, as (eventType, payload) in order. */
    private List<EventEnvelope<?>> emitted() {
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<EventEnvelope<?>> captor = ArgumentCaptor.forClass((Class) EventEnvelope.class);
        verify(outbox, org.mockito.Mockito.atLeast(0)).append(captor.capture());
        return captor.getAllValues();
    }

    private static SocialEvents.EngagementChanged change(EventEnvelope<?> e) {
        return (SocialEvents.EngagementChanged) e.payload();
    }

    @Test
    void aNewLikeAddsOneToTheCountAndAnotherPersonsLikeAlsoNotifiesTheOwner() {
        videoIsEligible();
        when(repository.like(videoId, viewerId)).thenReturn(true);

        service.like(videoId, viewerId);

        List<EventEnvelope<?>> events = emitted();
        assertThat(events).extracting(EventEnvelope::eventType)
                .containsExactly(EventTypes.SOCIAL_VIDEO_ENGAGEMENT_CHANGED, EventTypes.SOCIAL_VIDEO_LIKED);
        assertThat(change(events.get(0))).isEqualTo(new SocialEvents.EngagementChanged(videoId, 1, 0));
    }

    @Test
    void likingYourOwnVideoStillCountsEvenThoughItNotifiesNobody() {
        videoIsEligible();
        when(repository.like(videoId, ownerId)).thenReturn(true);

        service.like(videoId, ownerId);

        assertThat(emitted()).extracting(EventEnvelope::eventType)
                .containsExactly(EventTypes.SOCIAL_VIDEO_ENGAGEMENT_CHANGED);
    }

    @Test
    void aRepeatedLikeChangesNothing() {
        videoIsEligible();
        when(repository.like(videoId, viewerId)).thenReturn(false);

        service.like(videoId, viewerId);

        verify(outbox, never()).append(any());
    }

    @Test
    void anUnlikeTakesOneOffButOnlyWhenALikeWasRemoved() {
        when(repository.unlike(videoId, viewerId)).thenReturn(true, false);

        service.unlike(videoId, viewerId);
        service.unlike(videoId, viewerId); // repeated: nothing was removed

        List<EventEnvelope<?>> events = emitted();
        assertThat(events).hasSize(1);
        assertThat(change(events.get(0))).isEqualTo(new SocialEvents.EngagementChanged(videoId, -1, 0));
    }

    @Test
    void aCommentAndAReplyEachAddOneToTheCommentCount() {
        videoIsEligible();
        String parentId = UUID.randomUUID().toString();
        when(repository.lockTopLevelCommentAuthor(parentId, videoId)).thenReturn(Optional.of(ownerId));
        when(repository.addComment(eq(videoId), eq(viewerId), anyString(), any(), any(), eq(false)))
                .thenAnswer(i -> new CommentView(
                        UUID.randomUUID().toString(), videoId, viewerId, i.getArgument(2), Instant.now(), null, 0, List.of()));

        service.comment(videoId, viewerId, "hi");
        service.reply(videoId, parentId, viewerId, "hello");

        assertThat(emitted()).filteredOn(e -> e.eventType().equals(EventTypes.SOCIAL_VIDEO_ENGAGEMENT_CHANGED))
                .extracting(e -> change(e))
                .containsExactly(
                        new SocialEvents.EngagementChanged(videoId, 0, 1),
                        new SocialEvents.EngagementChanged(videoId, 0, 1));
    }

    /** Comments weigh on the ranking and can be repeated, so a creator's own do not count there. */
    @Test
    void theOwnersOwnCommentIsAnnouncedButDoesNotMoveTheRankingTotal() {
        videoIsEligible();
        when(repository.addComment(eq(videoId), eq(ownerId), anyString(), isNull(), any(), eq(true)))
                .thenReturn(new CommentView("c1", videoId, ownerId, "hi", Instant.now(), null, 0, List.of()));

        service.comment(videoId, ownerId, "hi");

        assertThat(emitted()).extracting(EventEnvelope::eventType)
                .containsExactly(EventTypes.SOCIAL_VIDEO_COMMENTED);
    }

    @Test
    void removingATopLevelCommentTakesOffTheCommentAndTheRepliesThatWentWithIt() {
        videoIsEligible();
        String commentId = UUID.randomUUID().toString();
        when(repository.findForDelete(commentId))
                .thenReturn(Optional.of(new SocialRepository.CommentOwnership(commentId, videoId, viewerId, null)));
        when(repository.softDeleteComment(videoId, commentId, viewerId, true)).thenReturn(new SocialRepository.Hidden(4, 3)); // itself and three replies, one of them the owner's

        service.deleteComment(videoId, commentId, viewerId);

        List<EventEnvelope<?>> events = emitted();
        assertThat(events).extracting(EventEnvelope::eventType)
                .containsExactly(EventTypes.SOCIAL_VIDEO_ENGAGEMENT_CHANGED, EventTypes.SOCIAL_COMMENT_DELETED);
        assertThat(change(events.get(0))).isEqualTo(new SocialEvents.EngagementChanged(videoId, 0, -3));
        assertThat(events.get(1).aggregateId()).isEqualTo(commentId);
    }

    /** One key per thread, so the news of a removal cannot overtake the news of what it removed. */
    @Test
    void aReplyAndItsRemovalAreKeyedByTheCommentAboveIt() {
        videoIsEligible();
        String parentId = UUID.randomUUID().toString();
        String replyId = UUID.randomUUID().toString();
        when(repository.lockTopLevelCommentAuthor(parentId, videoId)).thenReturn(Optional.of(ownerId));
        when(repository.addComment(eq(videoId), eq(viewerId), anyString(), eq(parentId), any(), eq(false)))
                .thenReturn(new CommentView(replyId, videoId, viewerId, "hello", Instant.now(), parentId, 0, List.of()));
        when(repository.findForDelete(replyId))
                .thenReturn(Optional.of(new SocialRepository.CommentOwnership(replyId, videoId, viewerId, parentId)));
        when(repository.softDeleteComment(videoId, replyId, viewerId, false)).thenReturn(new SocialRepository.Hidden(1, 1));

        service.reply(videoId, parentId, viewerId, "hello");
        service.deleteComment(videoId, replyId, viewerId);

        assertThat(emitted())
                .filteredOn(e -> !e.eventType().equals(EventTypes.SOCIAL_VIDEO_ENGAGEMENT_CHANGED))
                .extracting(EventEnvelope::eventType, EventEnvelope::aggregateId)
                .containsExactly(
                        tuple(EventTypes.SOCIAL_COMMENT_REPLIED, parentId),
                        tuple(EventTypes.SOCIAL_COMMENT_DELETED, parentId));
    }

    @Test
    void removingACommentThatWasAlreadyHiddenChangesNothing() {
        videoIsEligible();
        String commentId = UUID.randomUUID().toString();
        when(repository.findForDelete(commentId))
                .thenReturn(Optional.of(new SocialRepository.CommentOwnership(commentId, videoId, viewerId, null)));
        when(repository.softDeleteComment(videoId, commentId, viewerId, true)).thenReturn(new SocialRepository.Hidden(0, 0));

        service.deleteComment(videoId, commentId, viewerId);

        verify(outbox, never()).append(any());
    }

    // --- Idempotency-Key: a retried comment is the same comment, not a second one

    private CommentView stored(String commentId, String body, String parentId) {
        return new CommentView(commentId, videoId, viewerId, body, Instant.now(), parentId, 0, List.of());
    }

    @Test
    void aKeyedCommentIsPostedOnceAndAnnouncedOnce() {
        videoIsEligible();
        when(repository.addCommentOnce(eq(videoId), eq(viewerId), eq("hi"), isNull(), any(), eq(false), eq("k1")))
                .thenReturn(Optional.of(stored("c1", "hi", null)));

        CommentView posted = service.comment(videoId, viewerId, "hi", " k1 ");

        assertThat(posted.commentId()).isEqualTo("c1");
        assertThat(emitted()).extracting(EventEnvelope::eventType)
                .containsExactlyInAnyOrder(
                        EventTypes.SOCIAL_VIDEO_COMMENTED, EventTypes.SOCIAL_VIDEO_ENGAGEMENT_CHANGED);
    }

    @Test
    void aRetryWithTheSameKeyReturnsTheOriginalAndEmitsNothing() {
        videoIsEligible();
        when(repository.addCommentOnce(eq(videoId), eq(viewerId), eq("hi"), isNull(), any(), eq(false), eq("k1")))
                .thenReturn(Optional.empty());
        when(repository.findCommentByKey(viewerId, "k1")).thenReturn(Optional.of(stored("c1", "hi", null)));

        CommentView again = service.comment(videoId, viewerId, "hi", "k1");

        assertThat(again.commentId()).isEqualTo("c1");
        verify(outbox, never()).append(any());
    }

    @Test
    void aKeyReusedForDifferentContentIsAConflictNotASilentReplay() {
        videoIsEligible();
        when(repository.addCommentOnce(any(), any(), any(), any(), any(), anyBoolean(), eq("k1"))).thenReturn(Optional.empty());
        when(repository.findCommentByKey(viewerId, "k1")).thenReturn(Optional.of(stored("c1", "first text", null)));

        assertThat(catchThrowable(() -> service.comment(videoId, viewerId, "other text", "k1")))
                .isInstanceOf(SocialExceptions.IdempotencyKeyConflict.class);
        verify(outbox, never()).append(any());
    }

    @Test
    void aKeyWhoseCommentWasRemovedIsAConflict() {
        videoIsEligible();
        when(repository.addCommentOnce(any(), any(), any(), any(), any(), anyBoolean(), eq("k1"))).thenReturn(Optional.empty());
        when(repository.findCommentByKey(viewerId, "k1")).thenReturn(Optional.empty());

        assertThat(catchThrowable(() -> service.comment(videoId, viewerId, "hi", "k1")))
                .isInstanceOf(SocialExceptions.IdempotencyKeyConflict.class);
    }

    @Test
    void aReplyRetryMustNameTheSameParent() {
        videoIsEligible();
        String parentId = UUID.randomUUID().toString();
        String otherParent = UUID.randomUUID().toString();
        when(repository.lockTopLevelCommentAuthor(otherParent, videoId)).thenReturn(Optional.of(ownerId));
        when(repository.addCommentOnce(any(), any(), any(), any(), any(), anyBoolean(), eq("k1"))).thenReturn(Optional.empty());
        when(repository.findCommentByKey(viewerId, "k1")).thenReturn(Optional.of(stored("r1", "hello", parentId)));

        assertThat(catchThrowable(() -> service.reply(videoId, otherParent, viewerId, "hello", "k1")))
                .isInstanceOf(SocialExceptions.IdempotencyKeyConflict.class);
    }

    @Test
    void aBlankKeyIsTreatedAsNoKey() {
        videoIsEligible();
        when(repository.addComment(eq(videoId), eq(viewerId), eq("hi"), isNull(), any(), eq(false)))
                .thenReturn(stored("c1", "hi", null));

        service.comment(videoId, viewerId, "hi", "   ");

        verify(repository, never()).addCommentOnce(any(), any(), any(), any(), any(), anyBoolean(), any());
    }
}
