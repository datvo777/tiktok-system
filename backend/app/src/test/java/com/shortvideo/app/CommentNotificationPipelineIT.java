package com.shortvideo.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.shortvideo.notification.domain.NotificationService;
import com.shortvideo.notification.domain.NotificationView;
import com.shortvideo.shared.events.Topics;
import com.shortvideo.social.api.EngagementReconciler;
import com.shortvideo.social.api.SocialDirectory;
import com.shortvideo.social.domain.CommentView;
import com.shortvideo.social.domain.SocialService;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * A comment through the real pipeline: service, outbox, relay, Kafka, then the notification and
 * ranking consumers. The topic has one partition here, so once a later comment's notification has
 * arrived, everything sent before it has been handled, which is how "nothing happened" is asserted.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Testcontainers
class CommentNotificationPipelineIT {

    @Container
    @SuppressWarnings("resource")
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17.4-alpine")
            .withDatabaseName("short_video")
            .withUsername("short_video_app")
            .withPassword("short_video_app");

    @Container
    @SuppressWarnings("resource")
    static KafkaContainer kafka = new KafkaContainer(DockerImageName.parse("apache/kafka:3.8.0"));

    @Container
    static GenericContainer<?> redisServer = TestRedis.newContainer();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestRedis.register(registry, redisServer);
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);
        registry.add("shortvideo.outbox.enabled", () -> "true");
        registry.add("shortvideo.social.comment-rate-limit.enabled", () -> "false");
    }

    @BeforeAll
    static void createTopic() throws Exception {
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", kafka.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(Topics.SOCIAL_EVENTS, 1, (short) 1)))
                    .all()
                    .get(30, TimeUnit.SECONDS);
        }
    }

    @Autowired SocialService social;
    @Autowired SocialDirectory directory;
    @Autowired EngagementReconciler reconciler;
    @Autowired NotificationService notifications;
    @Autowired KafkaTemplate<String, String> producer;
    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;

    @Test
    void aCommentNotifiesTheOwnerOnceAndTheirOwnCommentsNeitherNotifyNorRank() throws Exception {
        String owner = account();
        String video = video(owner);
        String viewer = account();

        social.comment(video, owner, "first!");
        CommentView asked = social.comment(video, viewer, "what song is this?");
        social.reply(video, asked.commentId(), owner, "no idea");

        await("the owner's notification", () -> inbox(owner).size() == 1);
        await("the viewer's reply notification", () -> inbox(viewer).size() == 1);
        assertThat(inbox(owner)).extracting(NotificationView::relatedCommentId).containsExactly(asked.commentId());

        // Redeliver the comment event, then push a later one through behind it.
        String payload = jdbc.queryForObject(
                "SELECT payload::text FROM platform.outbox_event WHERE event_type = 'social.video.commented'"
                        + " AND aggregate_id = ?",
                String.class,
                asked.commentId());
        producer.send(Topics.SOCIAL_EVENTS, asked.commentId(), payload).get(30, TimeUnit.SECONDS);
        social.comment(video, account(), "later");
        await("the later comment", () -> inbox(owner).size() >= 2);
        assertThat(inbox(owner)).hasSize(2);

        // Two comments by other people rank; the owner's comment and reply are shown but do not.
        await("the ranking total", () -> ranked(video) == 2);
        assertThat(social.videoCounts(video, null).counts().commentCount()).isEqualTo(4);
        assertThat(reconcileAll()).as("totals that disagreed with the source tables").isZero();
        assertThat(ranked(video)).isEqualTo(2);

        // Removing the thread takes off one ranked comment, not the owner's reply inside it.
        social.deleteComment(video, asked.commentId(), owner);
        await("the ranking total after the delete", () -> ranked(video) == 1);
        assertThat(social.videoCounts(video, null).counts().commentCount()).isEqualTo(2);
    }

    @Test
    void removingACommentWithdrawsWhatItNotifiedAndALaterOneNotifiesAgain() throws Exception {
        String owner = account();
        String video = video(owner);
        String viewer = account();
        String other = account();

        CommentView typo = social.comment(video, viewer, "nice vidoe");
        await("the notification", () -> inbox(owner).size() == 1);

        social.deleteComment(video, typo.commentId(), viewer);
        await("its withdrawal", () -> inbox(owner).isEmpty());
        assertThat(notifications.listForRecipient(owner, null, 0).unreadCount()).isZero();
        assertThat(notifications.markAllRead(owner)).as("a withdrawn one is not there to read").isZero();

        CommentView fixed = social.comment(video, viewer, "nice video");
        await("the new one", () -> inbox(owner).size() == 1);
        assertThat(inbox(owner)).extracting(NotificationView::relatedCommentId).containsExactly(fixed.commentId());

        // A reply notification goes when the comment above it goes.
        CommentView reply = social.reply(video, fixed.commentId(), other, "agreed");
        await("the reply notification", () -> inbox(viewer).size() == 1);
        assertThat(inbox(viewer)).extracting(NotificationView::relatedCommentId).containsExactly(reply.commentId());

        social.deleteComment(video, fixed.commentId(), owner);
        await("both withdrawals", () -> inbox(owner).isEmpty() && inbox(viewer).isEmpty());
    }

    @Test
    void aFoldedNotificationStaysWhileAnyOfItsCommentsDoes() throws Exception {
        String owner = account();
        String video = video(owner);
        String viewer = account();

        CommentView first = social.comment(video, viewer, "first take");
        CommentView second = social.comment(video, viewer, "second thought");
        social.comment(video, account(), "marker");
        await("both notifications", () -> inbox(owner).size() == 2);

        social.deleteComment(video, first.commentId(), viewer);
        await("the move to the other comment", () -> inbox(owner).stream()
                .noneMatch(n -> first.commentId().equals(n.relatedCommentId())));
        assertThat(inbox(owner))
                .extracting(NotificationView::relatedCommentId)
                .hasSize(2)
                .contains(second.commentId());

        social.deleteComment(video, second.commentId(), viewer);
        await("its withdrawal", () -> inbox(owner).size() == 1);

        // Replies fold the same way, and removing the thread above them takes them all.
        CommentView question = social.comment(video, owner, "ask me anything");
        CommentView early = social.reply(video, question.commentId(), viewer, "why?");
        CommentView late = social.reply(video, question.commentId(), viewer, "how?");
        social.comment(video, account(), "second marker");
        await("the reply and the marker", () -> inbox(owner).size() == 3);

        social.deleteComment(video, early.commentId(), viewer);
        await("the move to the other reply", () -> inbox(owner).stream()
                .anyMatch(n -> late.commentId().equals(n.relatedCommentId())));
        assertThat(inbox(owner)).hasSize(3);

        social.deleteComment(video, question.commentId(), owner);
        await("the thread's withdrawal", () -> inbox(owner).size() == 2);
    }

    @Test
    void aReplyStillBeingPostedWhenItsThreadIsRemovedGoesWithIt() throws Exception {
        String owner = account();
        String video = video(owner);
        String asker = account();
        String replier = account();
        CommentView question = social.comment(video, asker, "anyone?");

        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            // Hold the reply uncommitted while another request removes the comment above it.
            Future<?> removal = transactions.execute(tx -> {
                social.reply(video, question.commentId(), replier, "me");
                Future<?> started = other.submit(() -> social.deleteComment(video, question.commentId(), owner));
                waitBriefly(started);
                return started;
            });
            removal.get(30, TimeUnit.SECONDS);
        } finally {
            other.shutdownNow();
        }

        assertThat(social.videoCounts(video, null).counts().commentCount()).isZero();
        social.comment(video(asker), account(), "marker");
        await("the marker", () -> inbox(asker).stream().anyMatch(n -> n.type().equals("NEW_COMMENT")));
        assertThat(inbox(asker)).extracting(NotificationView::type).containsExactly("NEW_COMMENT");
    }

    /** Long enough for a removal that is not held back to finish. */
    private static void waitBriefly(Future<?> future) {
        try {
            future.get(2, TimeUnit.SECONDS);
        } catch (TimeoutException expected) {
            // Waiting for the reply to commit.
        } catch (InterruptedException | ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aLinkedCommentIsReadableWithItsThreadUntilItIsRemoved() {
        String owner = account();
        String video = video(owner);
        CommentView top = social.comment(video, account(), "question");
        CommentView reply = social.reply(video, top.commentId(), account(), "answer");

        var response = rest.getForEntity(thread(video, reply.commentId()), Map.class);
        assertThat(response.getStatusCode()).as("%s", response.getBody()).isEqualTo(HttpStatus.OK);
        Map<?, ?> body = response.getBody();
        assertThat(((Map<?, ?>) body.get("comment")).get("commentId")).isEqualTo(top.commentId());
        assertThat(((Map<?, ?>) body.get("reply")).get("commentId")).isEqualTo(reply.commentId());
        assertThat(rest.getForObject(thread(video, top.commentId()), Map.class).get("reply")).isNull();
        assertThat(rest.getForEntity(thread(video(owner), top.commentId()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);

        social.deleteComment(video, top.commentId(), owner);
        assertThat(rest.getForEntity(thread(video, reply.commentId()), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    private static String thread(String video, String comment) {
        return "/api/v1/videos/" + video + "/comments/" + comment;
    }

    private List<NotificationView> inbox(String account) {
        return notifications.listForRecipient(account, null, 0).items();
    }

    private long ranked(String video) {
        return directory.engagementForAll(List.of(video)).get(video).commentCount();
    }

    private int reconcileAll() {
        int corrected = 0;
        String cursor = null;
        do {
            EngagementReconciler.Sweep sweep = reconciler.reconcile(cursor, 1000, Duration.ZERO);
            corrected += sweep.corrected();
            cursor = sweep.lastVideoId();
        } while (cursor != null);
        return corrected;
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("timed out waiting for " + what).isLessThan(deadline);
            Thread.sleep(100);
        }
    }

    private String account() {
        String id = UUID.randomUUID().toString();
        jdbc.update(
                "INSERT INTO eligibility.account_eligibility (account_id, account_state, is_account_eligible,"
                        + " source_version, updated_at) VALUES (?, 'ACTIVE', true, 1, now())",
                id);
        return id;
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
