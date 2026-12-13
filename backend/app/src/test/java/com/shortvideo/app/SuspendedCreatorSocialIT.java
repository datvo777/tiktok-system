package com.shortvideo.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.shortvideo.eligibility.api.EligibilityCorrector;
import com.shortvideo.social.domain.SocialExceptions;
import com.shortvideo.social.domain.SocialService;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Suspending a creator changes only their account projection; their videos keep
 * {@code is_video_eligible = true}. Playback checks both, so a like, comment or share has to as
 * well, or a suspended creator's videos keep collecting engagement and notifications. Against real
 * PostgreSQL, with the suspension applied through the same projector the account events use.
 */
class SuspendedCreatorSocialIT extends AbstractDatabaseIT {

    @Autowired SocialService social;
    @Autowired EligibilityCorrector projector;
    @Autowired JdbcTemplate jdbc;

    @Test
    void suspendingTheCreatorStopsLikesAndCommentsAndReinstatingRestoresThem() {
        String creator = UUID.randomUUID().toString();
        String viewer = UUID.randomUUID().toString();
        projector.correctAccount(creator, "ACTIVE", 1);
        String video = video(creator);

        social.like(video, viewer);
        assertThat(likes(video)).isEqualTo(1);

        projector.correctAccount(creator, "SUSPENDED", 2);

        // The premise: the video row itself still says eligible.
        assertThat(jdbc.queryForObject(
                        "SELECT is_video_eligible FROM eligibility.video_eligibility WHERE video_id = ?",
                        Boolean.class,
                        video))
                .isTrue();
        String other = UUID.randomUUID().toString();
        assertThatThrownBy(() -> social.like(video, other)).isInstanceOf(SocialExceptions.VideoNotEligible.class);
        assertThatThrownBy(() -> social.comment(video, other, "hi")).isInstanceOf(SocialExceptions.VideoNotEligible.class);
        assertThatThrownBy(() -> social.share(video, other)).isInstanceOf(SocialExceptions.VideoNotEligible.class);
        assertThat(likes(video)).isEqualTo(1);

        // Taking a like back is never gated.
        social.unlike(video, viewer);
        assertThat(likes(video)).isZero();

        projector.correctAccount(creator, "ACTIVE", 3);
        social.like(video, other);
        assertThat(likes(video)).isEqualTo(1);
    }

    private long likes(String video) {
        return jdbc.queryForObject("SELECT count(*) FROM social.video_like WHERE video_id = ?::uuid", Long.class, video);
    }

    private String video(String creatorId) {
        String id = UUID.randomUUID().toString();
        jdbc.update(
                "INSERT INTO eligibility.video_eligibility (video_id, creator_id, processing_state, durability_state,"
                        + " asset_lifecycle_state, legal_serving_state, moderation_state, publication_state,"
                        + " publication_intent_requested, is_video_eligible, processing_version_source,"
                        + " moderation_version_source, publication_version_source, updated_at)"
                        + " VALUES (?, ?, 'READY', 'DURABLE', 'ACTIVE', 'CLEAR', 'APPROVED', 'PUBLISHED', true, true,"
                        + " 1, 1, 1, now())",
                id,
                creatorId);
        return id;
    }
}
