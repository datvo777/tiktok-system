package com.shortvideo.social.domain;

import com.shortvideo.account.api.AccountDirectory;
import com.shortvideo.account.api.AccountView;
import com.shortvideo.eligibility.api.EligibilityDirectory;
import com.shortvideo.eligibility.api.PublicEligibility;
import com.shortvideo.eligibility.api.VideoEligibilityView;
import com.shortvideo.shared.audit.AdminAction;
import com.shortvideo.shared.audit.AdminActionRecorder;
import com.shortvideo.shared.audit.AuditActions;
import com.shortvideo.shared.audit.AuditTargets;
import com.shortvideo.shared.revocation.DurableRevocationReader;
import com.shortvideo.shared.revocation.RevocationSubject;
import com.shortvideo.shared.events.AggregateTypes;
import com.shortvideo.shared.events.EventEnvelope;
import com.shortvideo.shared.events.EventTypes;
import com.shortvideo.shared.outbox.OutboxWriter;
import com.shortvideo.social.api.EngagementCounts;
import com.shortvideo.social.api.SocialCounts;
import com.shortvideo.social.api.SocialDirectory;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

@Service
public class SocialService implements SocialDirectory {

    private static final Logger log = LoggerFactory.getLogger(SocialService.class);
    private static final String PRODUCER = "short-video-backend";
    private static final String MODULE = "social";

    private final SocialRepository repository;
    private final EligibilityDirectory eligibilityDirectory;
    private final AccountDirectory accountDirectory;
    private final OutboxWriter outboxWriter;
    private final CommentRateLimiter commentRateLimiter;
    private final SocialWriteRateLimiter writeRateLimiter;
    private final DurableRevocationReader revocationReader;
    private final TransactionOperations transactions;
    private final AdminActionRecorder auditRecorder;
    private final Counter commentReplays;
    private final Counter replyReplays;

    /**
     * The rate-limited writes open their transaction through {@code transactions}, after the limit
     * has been checked, instead of being {@code @Transactional}: the check is a Redis call, and a
     * slow Redis must not leave every writer holding a database connection while it waits.
     */
    public SocialService(
            SocialRepository repository,
            EligibilityDirectory eligibilityDirectory,
            AccountDirectory accountDirectory,
            OutboxWriter outboxWriter,
            CommentRateLimiter commentRateLimiter,
            SocialWriteRateLimiter writeRateLimiter,
            DurableRevocationReader revocationReader,
            TransactionOperations transactions,
            AdminActionRecorder auditRecorder,
            MeterRegistry meters) {
        this.repository = repository;
        this.eligibilityDirectory = eligibilityDirectory;
        this.accountDirectory = accountDirectory;
        this.outboxWriter = outboxWriter;
        this.commentRateLimiter = commentRateLimiter;
        this.writeRateLimiter = writeRateLimiter;
        this.revocationReader = revocationReader;
        this.transactions = transactions;
        this.auditRecorder = auditRecorder;
        // Registered up front: a series that first appears already at 1 has no 0 before it, and
        // increase() would miss the first replay after every restart.
        this.commentReplays = replayCounter(meters, "comment");
        this.replyReplays = replayCounter(meters, "reply");
    }

    /**
     * Idempotent. The event is emitted only when a row was actually inserted, so
     * a client that re-sends a like — a retry, a double tap — does not produce a
     * second notification for the creator.
     */
    public void like(String videoId, String accountId) {
        writeRateLimiter.checkAllowed(SocialWriteRateLimiter.Action.LIKE, accountId);
        transactions.executeWithoutResult(tx -> addLike(videoId, accountId));
    }

    private void addLike(String videoId, String accountId) {
        String videoOwnerId = requireEligible(videoId).creatorId();
        boolean newlyLiked = repository.like(videoId, accountId);
        if (newlyLiked) {
            // The count changes whoever liked it; only the notification skips the owner.
            appendEngagement(videoId, 1, 0);
        }
        // Liking your own video is not news to you.
        if (newlyLiked && !accountId.equals(videoOwnerId)) {
            append(EventTypes.SOCIAL_VIDEO_LIKED, new SocialEvents.VideoLiked(videoId, accountId, videoOwnerId));
        }
    }

    @Transactional
    public void unlike(String videoId, String accountId) {
        // Only when a like was actually removed, so a repeated unlike cannot drive the count down.
        if (repository.unlike(videoId, accountId)) {
            appendEngagement(videoId, -1, 0);
        }
    }

    /**
     * Records that this viewer watched the video.
     *
     * <p>Called once the viewer has actually watched enough for it to count --
     * the client decides the threshold, this records the fact. Idempotent per
     * viewer in the sense that matters: a rewatch bumps their existing row rather
     * than inflating the public view count, which is distinct viewers.
     *
     * <p>Deliberately emits no event. A view is the highest-volume fact on the
     * platform by a wide margin, and putting one outbox row and one Kafka message
     * behind every play would swamp the relay for a signal nothing reacts to
     * synchronously. The video's stored view total is bumped in this transaction
     * instead, on the account's first view of it (see V55), so it is exact.
     */
    public void recordView(String videoId, String accountId, long watchedMs, boolean completed) {
        writeRateLimiter.checkAllowed(SocialWriteRateLimiter.Action.VIEW, accountId);
        transactions.executeWithoutResult(tx -> {
            requireEligible(videoId);
            repository.recordView(videoId, accountId, watchedMs, completed);
        });
    }

    @Override
    @Transactional(readOnly = true)
    public Set<String> viewedAmong(String viewerId, Collection<String> videoIds) {
        return repository.viewedAmong(viewerId, videoIds);
    }

    public void share(String videoId, String accountId) {
        writeRateLimiter.checkAllowed(SocialWriteRateLimiter.Action.SHARE, accountId);
        transactions.executeWithoutResult(tx -> {
            requireEligible(videoId);
            repository.share(videoId, accountId);
        });
    }

    /**
     * @param accountId null for a signed-out viewer. The totals are public; only
     *     {@code liked} is viewer-relative, and with no viewer it is false.
     */
    @Transactional(readOnly = true)
    public VideoCountsView videoCounts(String videoId, String accountId) {
        requireEligible(videoId);
        SocialCounts counts = repository.countsForDisplay(videoId);
        return new VideoCountsView(counts, accountId != null && repository.isLiked(videoId, accountId));
    }

    public CommentView comment(String videoId, String accountId, String body) {
        return comment(videoId, accountId, body, null);
    }

    /**
     * @param idempotencyKey optional. A retry with the key a comment was already posted under returns
     *     that comment and emits nothing, so a client that timed out and re-sent does not post twice
     *     or notify the creator twice. The retry still counts against the rate limit, as it must for
     *     the limit to mean anything.
     */
    public CommentView comment(String videoId, String accountId, String body, String idempotencyKey) {
        // Before any read: a throttled call should cost a counter increment, not a lookup.
        commentRateLimiter.checkAllowed(accountId);
        return transactions.execute(tx -> addComment(videoId, accountId, body, idempotencyKey));
    }

    private CommentView addComment(String videoId, String accountId, String body, String idempotencyKey) {
        String videoOwnerId = requireEligible(videoId).creatorId();
        String key = normalizeKey(idempotencyKey);
        boolean byOwner = accountId.equals(videoOwnerId);
        CommentView comment = insertComment(videoId, accountId, body, null, resolveMentions(body), byOwner, key);
        if (comment == null) {
            return replayOf(accountId, key, videoId, body, null);
        }
        // The owner's own comments are shown and counted, but do not rank their video (see V58).
        if (!byOwner) {
            appendEngagement(videoId, 0, 1);
        }
        append(
                EventTypes.SOCIAL_VIDEO_COMMENTED,
                comment.commentId(),
                new SocialEvents.VideoCommented(
                        videoId, accountId, videoOwnerId, comment.commentId(), mentionedIds(comment)));
        return comment;
    }

    /**
     * A reply is addressed to the author of the comment it answers, which is why
     * this emits {@code SOCIAL_COMMENT_REPLIED} rather than reusing the top-level
     * comment event: that event names the video owner as recipient, so replies
     * used to notify the wrong person and leave the right one in silence.
     */
    public CommentView reply(String videoId, String parentCommentId, String accountId, String body) {
        return reply(videoId, parentCommentId, accountId, body, null);
    }

    /** As {@link #comment(String, String, String, String)}; the key is per account, not per parent. */
    public CommentView reply(
            String videoId, String parentCommentId, String accountId, String body, String idempotencyKey) {
        commentRateLimiter.checkAllowed(accountId);
        return transactions.execute(tx -> addReply(videoId, parentCommentId, accountId, body, idempotencyKey));
    }

    private CommentView addReply(
            String videoId, String parentCommentId, String accountId, String body, String idempotencyKey) {
        String videoOwnerId = requireEligible(videoId).creatorId();
        // Before the lock below, so that a removal of the parent does not wait on this lookup too.
        List<CommentMention> mentions = resolveMentions(body);
        // One query both validates the parent and yields the person to notify. It also holds the
        // parent, so this reply cannot slip past a removal of it.
        String parentAuthorId = repository
                .lockTopLevelCommentAuthor(parentCommentId, videoId)
                .filter(author -> !isSuspended(author))
                .orElseThrow(() -> new SocialExceptions.CommentNotFound("No such comment on this video"));

        String key = normalizeKey(idempotencyKey);
        boolean byOwner = accountId.equals(videoOwnerId);
        CommentView reply = insertComment(videoId, accountId, body, parentCommentId, mentions, byOwner, key);
        if (reply == null) {
            return replayOf(accountId, key, videoId, body, parentCommentId);
        }
        if (!byOwner) {
            appendEngagement(videoId, 0, 1);
        }
        append(
                EventTypes.SOCIAL_COMMENT_REPLIED,
                parentCommentId,
                new SocialEvents.CommentReplied(
                        videoId,
                        accountId,
                        parentAuthorId,
                        videoOwnerId,
                        parentCommentId,
                        reply.commentId(),
                        mentionedIds(reply)));
        return reply;
    }

    /** @return the new comment, or null when {@code key} was already used by this account. */
    private CommentView insertComment(
            String videoId,
            String accountId,
            String body,
            String parentCommentId,
            List<CommentMention> mentions,
            boolean byOwner,
            String key) {
        if (key == null) {
            return repository.addComment(videoId, accountId, body, parentCommentId, mentions, byOwner);
        }
        return repository
                .addCommentOnce(videoId, accountId, body, parentCommentId, mentions, byOwner, key)
                .orElse(null);
    }

    private static List<String> mentionedIds(CommentView comment) {
        return comment.mentions().stream().map(CommentMention::accountId).toList();
    }

    /**
     * The comment a retried request already created. It must be the same request: a key reused for
     * different content, or for a comment since removed, is the client's bug and is refused rather
     * than answered with something it did not send.
     */
    private CommentView replayOf(
            String accountId, String key, String videoId, String body, String parentCommentId) {
        CommentView original = repository
                .findCommentByKey(accountId, key)
                .filter(c -> c.videoId().equals(videoId)
                        && c.body().equals(body)
                        && Objects.equals(c.parentCommentId(), parentCommentId))
                .orElseThrow(() -> new SocialExceptions.IdempotencyKeyConflict(
                        "This Idempotency-Key belongs to a different or removed comment; use a new key"));
        // A replay answers 201 like the first post, so the HTTP metrics cannot tell them apart.
        (parentCommentId == null ? commentReplays : replyReplays).increment();
        return original;
    }

    private static Counter replayCounter(MeterRegistry meters, String kind) {
        return Counter.builder("social.comment.replayed").tag("kind", kind).register(meters);
    }

    private static String normalizeKey(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        String trimmed = key.trim();
        return trimmed.length() > 200 ? trimmed.substring(0, 200) : trimmed;
    }

    /**
     * Resolved at write time, not read time: a handle is not reserved once its
     * owner changes or gives it up, so re-parsing the raw {@code @}-mention text
     * on every read would let an old mention silently start pointing at whoever
     * holds that handle now (see {@link AccountDirectory#findAllByHandle}).
     *
     * <p>Keeps the literal matched handle alongside the resolved account id
     * (rather than just the id) so a reader can find the exact span in the
     * body again later without re-checking anyone's current handle, and
     * iterates {@code handles} — not {@code resolved.values()} — to preserve
     * the order the mentions first appeared in.
     */
    private List<CommentMention> resolveMentions(String body) {
        Set<String> handles = Mentions.parse(body);
        if (handles.isEmpty()) {
            return List.of();
        }
        Map<String, AccountView> resolved = accountDirectory.findAllByHandle(handles);
        return handles.stream()
                .filter(resolved::containsKey)
                .map(handle -> new CommentMention(handle, resolved.get(handle).accountId()))
                .toList();
    }

    /** Default page size; the client may ask for less, never for more. */
    public static final int COMMENT_PAGE_SIZE = 50;
    public static final int MAX_COMMENT_PAGE_SIZE = 100;

    @Transactional(readOnly = true)
    public CommentPage listComments(String videoId, String cursor, int limit) {
        requireEligible(videoId);
        int size = boundedPageSize(limit);
        // One extra row answers "is there another page?" without a count query;
        // it is dropped before the page is returned.
        List<CommentView> rows =
                repository.listComments(videoId, CommentCursors.decode(cursor), size + 1);
        return withAuthorNames(withoutSuspendedAuthors(CommentPage.of(rows, size)));
    }

    @Transactional(readOnly = true)
    public CommentPage listReplies(String videoId, String parentCommentId, String cursor, int limit) {
        requireEligible(videoId);
        if (repository
                .topLevelCommentAuthor(parentCommentId, videoId)
                .filter(author -> !isSuspended(author))
                .isEmpty()) {
            throw new SocialExceptions.CommentNotFound("No such comment on this video");
        }
        int size = boundedPageSize(limit);
        List<CommentView> rows =
                repository.listReplies(parentCommentId, CommentCursors.decode(cursor), size + 1);
        return withAuthorNames(withoutSuspendedAuthors(CommentPage.of(rows, size)));
    }

    /**
     * One comment where it sits, which is what a notification links to: the top-level comment and,
     * when the id names a reply, that reply after it. Without this a client would have to page
     * through the whole list to find it.
     */
    @Transactional(readOnly = true)
    public CommentPage commentThread(String videoId, String commentId) {
        requireEligible(videoId);
        CommentView found = liveComment(videoId, commentId);
        List<CommentView> thread = found.parentCommentId() == null
                ? List.of(found)
                : List.of(liveComment(videoId, found.parentCommentId()), found);
        return withAuthorNames(new CommentPage(thread, null, Map.of(), Map.of()));
    }

    private CommentView liveComment(String videoId, String commentId) {
        return repository
                .findLiveComment(videoId, commentId)
                .filter(comment -> !isSuspended(comment.accountId()))
                .orElseThrow(() -> new SocialExceptions.CommentNotFound("No such comment on this video"));
    }

    /**
     * A suspended account's comments are not shown, and come back if it is reinstated: nothing is
     * written, the revocation record is asked on each read, as search and the feed do.
     */
    private boolean isSuspended(String accountId) {
        return revocationReader.isActive(RevocationSubject.ACCOUNT, accountId);
    }

    /** Applied after the cursor is taken, so a page can be short, or empty, and still have a next one. */
    private CommentPage withoutSuspendedAuthors(CommentPage page) {
        if (page.items().isEmpty()) {
            return page;
        }
        Set<String> suspended = revocationReader.activeAmong(
                RevocationSubject.ACCOUNT,
                page.items().stream().map(CommentView::accountId).distinct().toList());
        if (suspended.isEmpty()) {
            return page;
        }
        List<CommentView> visible = page.items().stream()
                .filter(c -> !suspended.contains(c.accountId()))
                .toList();
        return new CommentPage(visible, page.nextCursor(), Map.of(), Map.of());
    }

    private static int boundedPageSize(int requested) {
        if (requested <= 0) {
            return COMMENT_PAGE_SIZE;
        }
        return Math.min(requested, MAX_COMMENT_PAGE_SIZE);
    }

    /**
     * Removes a comment. Permitted to its author, and to the owner of the video
     * it sits on — a creator moderating their own comment section is the other
     * half of why this exists.
     *
     * <p>Soft: the row is retained and only its visibility changes, so replies
     * are not orphaned and an abuse investigation can still see what was said.
     * Deleting a top-level comment takes its replies with it, because answers to
     * a question nobody can see any more are not worth showing.
     *
     * <p>Idempotent — deleting an already-deleted comment reports success rather
     * than an error, since the caller's intended state is the one that holds.
     */
    @Transactional
    public void deleteComment(String videoId, String commentId, String actorAccountId) {
        String videoOwnerId = requireEligible(videoId).creatorId();
        var comment = repository
                .findForDelete(commentId)
                .filter(c -> c.videoId().equals(videoId))
                .orElse(null);
        if (comment == null) {
            return; // already deleted, or never existed on this video
        }
        if (!actorAccountId.equals(comment.accountId()) && !actorAccountId.equals(videoOwnerId)) {
            // Indistinguishable from "no such comment" on purpose: a caller
            // should not be able to probe for comment ids they cannot touch.
            throw new SocialExceptions.CommentNotFound("No such comment on this video");
        }
        hide(videoId, comment.commentId(), comment.parentCommentId(), actorAccountId);
    }

    /** What a moderator reads before deciding on a reported comment, removed or not. */
    @Transactional(readOnly = true)
    public ModeratedComment commentForModeration(String commentId) {
        return repository
                .findForModeration(commentId)
                .orElseThrow(() -> new SocialExceptions.CommentNotFound("No such comment"));
    }

    /**
     * A moderator taking down a comment. Unlike {@link #deleteComment} it does not ask whether the
     * video is still being served: a comment under a held video is as reportable as any other, and
     * would be back with the video. Idempotent, and audited only by the call that removed something.
     */
    @Transactional
    public void removeCommentAsModerator(String commentId, String moderatorAccountId, String reason) {
        ModeratedComment comment = commentForModeration(commentId);
        if (comment.deletedAt() != null) {
            return;
        }
        SocialRepository.Hidden hidden =
                hide(comment.videoId(), comment.commentId(), comment.parentCommentId(), moderatorAccountId);
        if (hidden.total() > 0) {
            auditRecorder.record(AdminAction.of(
                    moderatorAccountId,
                    AuditActions.COMMENT_REMOVED,
                    AuditTargets.COMMENT,
                    comment.commentId(),
                    reason));
        }
    }

    /**
     * Soft-deletes a comment, with its replies when it is top-level, and tells the counts and
     * notifications. Who may is the caller's question.
     */
    private SocialRepository.Hidden hide(
            String videoId, String commentId, String parentCommentId, String actorAccountId) {
        SocialRepository.Hidden hidden =
                repository.softDeleteComment(videoId, commentId, actorAccountId, parentCommentId == null);
        if (hidden.ranked() > 0) {
            appendEngagement(videoId, 0, -hidden.ranked());
        }
        if (hidden.total() > 0) {
            append(
                    EventTypes.SOCIAL_COMMENT_DELETED,
                    threadOf(commentId, parentCommentId),
                    new SocialEvents.CommentDeleted(videoId, commentId));
        }
        return hidden;
    }

    /**
     * The key a comment's events share: its top-level comment. A removal then cannot overtake the
     * news of what it removed, whether that was the comment itself or a reply under it.
     */
    private static String threadOf(String commentId, String parentCommentId) {
        return parentCommentId == null ? commentId : parentCommentId;
    }

    /**
     * Resolves every author on the page in one query.
     *
     * <p>Comments used to render as {@code @a1b2c3d4e5} -- the first ten hex
     * characters of the author's UUID, fabricated client-side -- because the
     * payload carried no name at all and there is no username in this system.
     * One batched lookup here is what turns a thread of hex into a thread of
     * people.
     */
    private CommentPage withAuthorNames(CommentPage page) {
        if (page.items().isEmpty()) {
            return page;
        }
        Set<String> authorIds =
                page.items().stream().map(CommentView::accountId).collect(java.util.stream.Collectors.toSet());
        Map<String, AccountView> authors = accountDirectory.findAll(authorIds);
        Map<String, String> names = authors.entrySet().stream()
                .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, e -> e.getValue().displayName()));
        Map<String, String> handles = authors.entrySet().stream()
                .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, e -> e.getValue().handle()));
        return new CommentPage(page.items(), page.nextCursor(), names, handles);
    }

    /**
     * One page of comments, the cursor that continues it (null at the end), and
     * the display name of every author on the page.
     */
    public record CommentPage(
            List<CommentView> items,
            String nextCursor,
            Map<String, String> authorNames,
            Map<String, String> authorHandles) {
        static CommentPage of(List<CommentView> rows, int pageSize) {
            if (rows.size() <= pageSize) {
                return new CommentPage(List.copyOf(rows), null, Map.of(), Map.of());
            }
            List<CommentView> page = List.copyOf(rows.subList(0, pageSize));
            CommentView last = page.get(page.size() - 1);
            return new CommentPage(
                    page, CommentCursors.encode(last.createdAt(), last.commentId()), Map.of(), Map.of());
        }
    }

    public void follow(String followerId, String followeeId) {
        if (followerId.equals(followeeId)) {
            throw new SocialExceptions.CannotFollowSelf("Cannot follow your own account");
        }
        writeRateLimiter.checkAllowed(SocialWriteRateLimiter.Action.FOLLOW, followerId);
        transactions.executeWithoutResult(tx -> addFollow(followerId, followeeId));
    }

    private void addFollow(String followerId, String followeeId) {
        accountDirectory
                .find(followeeId)
                .filter(AccountView::isEligible)
                .orElseThrow(() -> {
                    log.debug("Follow attempted on ineligible/suspended account {}", followeeId);
                    return new SocialExceptions.CreatorNotFound("No such creator");
                });
        if (repository.follow(followerId, followeeId)) {
            append(EventTypes.SOCIAL_CREATOR_FOLLOWED, new SocialEvents.CreatorFollowed(followerId, followeeId));
        }
    }

    @Transactional
    public void unfollow(String followerId, String followeeId) {
        repository.unfollow(followerId, followeeId);
    }

    /**
     * A non-active creator answers "not found" rather than returning their state.
     * Reporting {@code SUSPENDED} told any signed-in user which accounts had been
     * actioned — the one place that leaked it, while the login path, the video
     * reads and the media gateway all take care not to.
     */
    @Transactional(readOnly = true)
    public CreatorProfileView profile(String accountId, String viewerId) {
        AccountView account = accountDirectory
                .find(accountId)
                .filter(AccountView::isEligible)
                .orElseThrow(() -> {
                    log.debug("Creator profile requested for ineligible/suspended account {}", accountId);
                    return new SocialExceptions.CreatorNotFound("No such creator");
                });
        return new CreatorProfileView(
                account.accountId(),
                account.displayName(),
                account.handle(),
                account.bio(),
                repository.followerCount(accountId),
                repository.followingCount(accountId),
                // Viewer-relative, and false when there is no viewer.
                viewerId != null && !accountId.equals(viewerId) && repository.isFollowing(viewerId, accountId));
    }

    @Override
    @Transactional(readOnly = true)
    public SocialCounts countsFor(String videoId) {
        return repository.countsFor(videoId);
    }

    @Override
    @Transactional(readOnly = true)
    public boolean isFollowing(String followerId, String followeeId) {
        return repository.isFollowing(followerId, followeeId);
    }

    @Override
    @Transactional(readOnly = true)
    public Map<String, EngagementCounts> engagementForAll(Collection<String> videoIds) {
        return repository.engagementForAll(videoIds);
    }

    @Override
    @Transactional(readOnly = true)
    public Set<String> followedAmong(String followerId, Collection<String> creatorIds) {
        return repository.followedAmong(followerId, creatorIds);
    }

    @Override
    @Transactional(readOnly = true)
    public Set<String> followedCreators(String followerId, int limit) {
        return repository.followedCreators(followerId, limit);
    }

    /**
     * The same allow as public playback: the video's own conjuncts <em>and</em> its creator's account,
     * and then an active revocation on either. The eligibility projection is fed by events and so
     * trails a takedown, whereas the revocation record is written with it; the feed, search and the
     * media gateway all ask for it, and without it here a removed video kept taking likes, comments
     * and shares until the projection caught up.
     * {@code isVideoEligible} never encodes account state, so checking it alone left a suspended
     * creator's videos open to likes, comments, shares and the notifications they raise.
     * The reason a call was refused is not surfaced: a missing video, a hidden one, a revoked one and
     * a suspended creator all answer alike.
     */
    private VideoEligibilityView requireEligible(String videoId) {
        VideoEligibilityView video =
                switch (PublicEligibility.evaluate(eligibilityDirectory, videoId)) {
                    case PublicEligibility.Allowed allowed -> allowed.video();
                    case PublicEligibility.Refused refused -> {
                        log.debug("Social action on video {} refused: {}", videoId, refused.reason().description());
                        throw new SocialExceptions.VideoNotEligible("Video is not available");
                    }
                };
        if (revocationReader.isActive(RevocationSubject.VIDEO, videoId)
                || revocationReader.isActive(RevocationSubject.ACCOUNT, video.creatorId())) {
            log.debug("Social action on video {} refused: an active revocation", videoId);
            throw new SocialExceptions.VideoNotEligible("Video is not available");
        }
        return video;
    }

    /**
     * Records, in the transaction that changed it, how a video's like and comment totals moved.
     * The feed's count table is brought up to date from this event rather than here, so a like
     * of a viral video does not queue behind every other like of it on one row's lock.
     *
     * <p>Each event gets a fresh aggregate id, because the relay
     * sends one aggregate's events strictly one at a time; keying these by video would cap the
     * most-liked video at about a hundred changes a second. Order does not matter: deltas add.
     */
    private void appendEngagement(String videoId, int likeDelta, int commentDelta) {
        append(
                EventTypes.SOCIAL_VIDEO_ENGAGEMENT_CHANGED,
                new SocialEvents.EngagementChanged(videoId, likeDelta, commentDelta));
    }

    private void append(String eventType, Object payload) {
        append(eventType, UUID.randomUUID().toString(), payload);
    }

    /**
     * @param aggregateId events sharing one are published in the order they were written. A comment
     *     thread's events share one (see {@link #threadOf}).
     */
    private void append(String eventType, String aggregateId, Object payload) {
        outboxWriter.append(new EventEnvelope<>(
                UUID.randomUUID(),
                eventType,
                1,
                AggregateTypes.SOCIAL,
                aggregateId,
                // Only has to be unique per aggregate (the outbox enforces that), and two replies to
                // one thread can fall in the same millisecond. Nothing orders social events by it.
                ThreadLocalRandom.current().nextLong(1L << 53),
                Instant.now(),
                PRODUCER,
                MODULE,
                MDC.get("correlationId"),
                null,
                payload));
    }
}
