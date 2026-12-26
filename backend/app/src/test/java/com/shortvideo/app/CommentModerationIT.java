package com.shortvideo.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.shortvideo.shared.revocation.DurableRevocationWriter;
import com.shortvideo.shared.revocation.RevocationClearCommand;
import com.shortvideo.shared.revocation.RevocationCommand;
import com.shortvideo.shared.revocation.RevocationSources;
import com.shortvideo.shared.revocation.RevocationSubjects;
import com.shortvideo.social.domain.CommentView;
import com.shortvideo.social.domain.SocialExceptions;
import com.shortvideo.social.domain.SocialService;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Comments stop being shown while their author is suspended, without anyone deleting them. Against
 * real PostgreSQL.
 */
class CommentModerationIT extends AbstractDatabaseIT {

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("shortvideo.social.write-rate-limit.enabled", () -> "false");
        registry.add("shortvideo.social.comment-rate-limit.enabled", () -> "false");
    }

    @Autowired SocialService social;
    @Autowired DurableRevocationWriter revocations;
    @Autowired TransactionTemplate transactions;
    @Autowired JdbcTemplate jdbc;

    @Test
    void aSuspendedAccountsCommentsAreHiddenUntilItIsReinstated() {
        String video = eligibleVideo();
        String suspended = account();
        CommentView kept = social.comment(video, account(), "kept");
        CommentView keptReply = social.reply(video, kept.commentId(), account(), "kept reply");
        CommentView hiddenReply = social.reply(video, kept.commentId(), suspended, "hidden reply");
        CommentView hidden = social.comment(video, suspended, "hidden");

        suspend(suspended);

        // The newest comment is the hidden one: an empty page that still leads to the next.
        var first = social.listComments(video, null, 1);
        assertThat(first.items()).isEmpty();
        assertThat(ids(social.listComments(video, first.nextCursor(), 1).items()))
                .containsExactly(kept.commentId());
        assertThat(ids(social.listReplies(video, kept.commentId(), null, 0).items()))
                .containsExactly(keptReply.commentId());
        assertNotFound(() -> social.listReplies(video, hidden.commentId(), null, 0));
        assertNotFound(() -> social.commentThread(video, hidden.commentId()));
        assertNotFound(() -> social.commentThread(video, hiddenReply.commentId()));
        assertNotFound(() -> social.reply(video, hidden.commentId(), account(), "to nobody"));

        reinstate(suspended);

        assertThat(ids(social.listComments(video, null, 0).items()))
                .containsExactly(hidden.commentId(), kept.commentId());
        assertThat(ids(social.listReplies(video, kept.commentId(), null, 0).items()))
                .containsExactly(keptReply.commentId(), hiddenReply.commentId());
    }

    private static void assertNotFound(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOf(SocialExceptions.CommentNotFound.class);
    }

    private static List<String> ids(List<CommentView> comments) {
        return comments.stream().map(CommentView::commentId).toList();
    }

    private void suspend(String accountId) {
        transactions.executeWithoutResult(tx -> revocations.activate(new RevocationCommand(
                RevocationSubjects.ACCOUNT, accountId, RevocationSources.ACCOUNT_SUSPENSION, 2, "test")));
    }

    private void reinstate(String accountId) {
        transactions.executeWithoutResult(tx -> revocations.clear(new RevocationClearCommand(
                RevocationSubjects.ACCOUNT, accountId, RevocationSources.ACCOUNT_SUSPENSION, 2)));
    }

    private static String account() {
        return UUID.randomUUID().toString();
    }

    /** A video the eligibility projection says is servable, created by someone else. */
    private String eligibleVideo() {
        String videoId = UUID.randomUUID().toString();
        String creatorId = UUID.randomUUID().toString();
        jdbc.update(
                "INSERT INTO eligibility.account_eligibility (account_id, account_state, is_account_eligible,"
                        + " source_version, updated_at) VALUES (?, 'ACTIVE', true, 1, now())",
                creatorId);
        jdbc.update(
                """
                INSERT INTO eligibility.video_eligibility (
                    video_id, creator_id, processing_state, durability_state, asset_lifecycle_state,
                    legal_serving_state, moderation_state, publication_state, publication_intent_requested,
                    is_video_eligible, processing_version_source, moderation_version_source,
                    publication_version_source, updated_at)
                VALUES (?, ?, 'READY', 'DURABLE', 'ACTIVE', 'CLEAR', 'APPROVED', 'PUBLISHED', true,
                    true, 1, 1, 1, now())
                """,
                videoId,
                creatorId);
        return videoId;
    }
}
