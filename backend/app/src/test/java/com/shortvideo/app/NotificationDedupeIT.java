package com.shortvideo.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.shortvideo.notification.domain.CommentReference;
import com.shortvideo.notification.domain.NotificationService;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Notification deduplication and comment removal ordering against real PostgreSQL.
 */
class NotificationDedupeIT extends AbstractDatabaseIT {

    @Autowired NotificationService notifications;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;

    @Test
    void theSameKeyForTheSameRecipientCreatesOneRowAndOtherKeysAndRecipientsAreUnaffected() {
        String creator = UUID.randomUUID().toString();
        String otherCreator = UUID.randomUUID().toString();
        String video = UUID.randomUUID().toString();

        assertThat(notifications.create(creator, "NEW_LIKE", "A liked your video.", video, "like:a:" + video)).isTrue();
        assertThat(notifications.create(creator, "NEW_LIKE", "A liked your video.", video, "like:a:" + video)).isFalse();
        assertThat(notifications.create(creator, "NEW_LIKE", "B liked your video.", video, "like:b:" + video)).isTrue();
        assertThat(notifications.create(otherCreator, "NEW_LIKE", "A liked your video.", video, "like:a:" + video)).isTrue();

        assertThat(count(creator)).isEqualTo(2);
        assertThat(count(otherCreator)).isEqualTo(1);
    }

    @Test
    void notificationsWithoutAKeyAreNeverMerged() {
        String creator = UUID.randomUUID().toString();

        notifications.create(creator, "NEW_COMMENT", "A commented.", null);
        notifications.create(creator, "NEW_COMMENT", "A commented.", null);

        assertThat(count(creator)).isEqualTo(2);
    }

    @Test
    void aCommentRemovedBeforeItsCreateArrivesDoesNotNotify() {
        String creator = UUID.randomUUID().toString();
        String video = UUID.randomUUID().toString();
        String commentId = UUID.randomUUID().toString();

        notifications.retractForComment(commentId);
        boolean created = notifications.create(
                creator,
                "NEW_COMMENT",
                "A commented on your video.",
                video,
                "comment:a:" + video + ":1",
                new CommentReference(commentId, null));

        assertThat(created).isFalse();
        assertThat(count(creator)).isZero();
    }

    @Test
    void aReplyWhoseParentWasRemovedBeforeItArrivesDoesNotNotify() {
        String parentAuthor = UUID.randomUUID().toString();
        String video = UUID.randomUUID().toString();
        String parentId = UUID.randomUUID().toString();
        String replyId = UUID.randomUUID().toString();

        notifications.retractForComment(parentId);
        boolean created = notifications.create(
                parentAuthor,
                "COMMENT_REPLY",
                "B replied to your comment.",
                video,
                "reply:b:" + parentId + ":1",
                new CommentReference(replyId, parentId));

        assertThat(created).isFalse();
        assertThat(count(parentAuthor)).isZero();
    }

    @Test
    void aLateCommentRemovedEarlierDoesNotRestoreARetractedNotification() {
        String creator = UUID.randomUUID().toString();
        String video = UUID.randomUUID().toString();
        String key = "comment:a:" + video + ":1";
        String first = UUID.randomUUID().toString();
        String lateRemoved = UUID.randomUUID().toString();

        assertThat(notifications.create(
                        creator, "NEW_COMMENT", "A commented.", video, key, new CommentReference(first, null)))
                .isTrue();
        notifications.retractForComment(first);
        notifications.retractForComment(lateRemoved);

        boolean created = notifications.create(
                creator, "NEW_COMMENT", "A commented.", video, key, new CommentReference(lateRemoved, null));

        assertThat(created).isFalse();
        assertThat(notifications.listForRecipient(creator, null, 0).items()).isEmpty();
    }

    @Test
    void concurrentCreatesOnTheSameKeySucceedWithoutFailingAndEmitOneNotification() throws Exception {
        String creator = UUID.randomUUID().toString();
        String video = UUID.randomUUID().toString();
        String key = "comment:burst:" + video + ":1";
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch ready = new CountDownLatch(4);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Boolean>> results = java.util.stream.IntStream.range(0, 4)
                    .mapToObj(i -> pool.submit(() -> {
                        ready.countDown();
                        start.await();
                        return notifications.create(
                                creator,
                                "NEW_COMMENT",
                                "A commented.",
                                video,
                                key,
                                new CommentReference(UUID.randomUUID().toString(), null));
                    }))
                    .toList();
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            long createdCount = 0;
            for (Future<Boolean> result : results) {
                if (result.get(15, TimeUnit.SECONDS)) {
                    createdCount++;
                }
            }

            assertThat(createdCount).isEqualTo(1);
            assertThat(count(creator)).isEqualTo(1);
            assertThat(jdbc.queryForObject(
                            "SELECT count(*) FROM notification.notification_comment nc"
                                    + " JOIN notification.notification n ON n.notification_id = nc.notification_id"
                                    + " WHERE n.recipient_account_id = ?::uuid",
                            Long.class,
                            creator))
                    .isEqualTo(4);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentCreateAndRetractForTheSameCommentLeavesNoVisibleNotification() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 10; i++) {
                String creator = UUID.randomUUID().toString();
                String video = UUID.randomUUID().toString();
                String commentId = UUID.randomUUID().toString();
                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch start = new CountDownLatch(1);

                Future<Boolean> createFuture = pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return notifications.create(
                            creator,
                            "NEW_COMMENT",
                            "A commented.",
                            video,
                            "comment:race:" + video + ":1",
                            new CommentReference(commentId, null));
                });
                Future<?> retractFuture = pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        throw new RuntimeException(e);
                    }
                    notifications.retractForComment(commentId);
                });

                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                start.countDown();
                createFuture.get(15, TimeUnit.SECONDS);
                retractFuture.get(15, TimeUnit.SECONDS);

                assertThat(notifications.listForRecipient(creator, null, 0).items())
                        .as("iteration %d", i)
                        .isEmpty();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void createAndRetractFailFastWhenAnotherSessionHoldsTheCommentLock() throws Exception {
        String creator = UUID.randomUUID().toString();
        String video = UUID.randomUUID().toString();
        String commentId = UUID.randomUUID().toString();
        HikariDataSource hikari = (HikariDataSource) dataSource;
        ExecutorService pool = Executors.newFixedThreadPool(2);

        try (Connection blocker =
                DriverManager.getConnection(hikari.getJdbcUrl(), hikari.getUsername(), hikari.getPassword())) {
            blocker.setAutoCommit(false);
            try (PreparedStatement ps = blocker.prepareStatement(
                    "SELECT pg_advisory_xact_lock(hashtextextended('notification.comment:' || ?, 0))")) {
                ps.setString(1, commentId);
                ps.execute();
            }

            Future<Throwable> createFailure = pool.submit(() -> catchThrowable(() -> notifications.create(
                    creator,
                    "NEW_COMMENT",
                    "A commented.",
                    video,
                    "comment:timeout:" + video + ":1",
                    new CommentReference(commentId, null))));
            Future<Throwable> retractFailure =
                    pool.submit(() -> catchThrowable(() -> notifications.retractForComment(commentId)));

            assertLockTimeout(createFailure.get(15, TimeUnit.SECONDS));
            assertLockTimeout(retractFailure.get(15, TimeUnit.SECONDS));
            blocker.rollback();
        } finally {
            pool.shutdownNow();
        }

        // Setting is LOCAL to each transaction and must not leak to pooled connections.
        assertThat(jdbc.queryForObject("SHOW lock_timeout", String.class)).isEqualTo("0");
    }

    @Test
    void markAllReadRespectsWatermarkAndSameTimestampTieBreaker() {
        String creator = UUID.randomUUID().toString();
        java.time.Instant t1 = java.time.Instant.parse("2026-12-29T10:00:00Z");
        java.time.Instant t2 = t1.plusSeconds(1);
        UUID olderId = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID seenId = UUID.fromString("00000000-0000-0000-0000-000000000002");
        UUID sameInstantNewerId = UUID.fromString("00000000-0000-0000-0000-000000000003");
        UUID laterId = UUID.fromString("00000000-0000-0000-0000-000000000004");

        insertRow(olderId, creator, "NEW_LIKE", t1.minusSeconds(1));
        insertRow(seenId, creator, "NEW_LIKE", t1);
        insertRow(sameInstantNewerId, creator, "NEW_LIKE", t1);
        insertRow(laterId, creator, "NEW_LIKE", t2);

        int marked = notifications.markAllRead(creator, t1, seenId);

        assertThat(marked).isEqualTo(2);
        assertThat(notifications.listForRecipient(creator, null, 0).unreadCount()).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                        "SELECT read FROM notification.notification WHERE notification_id = ?",
                        Boolean.class,
                        olderId))
                .isTrue();
        assertThat(jdbc.queryForObject(
                        "SELECT read FROM notification.notification WHERE notification_id = ?",
                        Boolean.class,
                        seenId))
                .isTrue();
        assertThat(jdbc.queryForObject(
                        "SELECT read FROM notification.notification WHERE notification_id = ?",
                        Boolean.class,
                        sameInstantNewerId))
                .isFalse();
        assertThat(jdbc.queryForObject(
                        "SELECT read FROM notification.notification WHERE notification_id = ?",
                        Boolean.class,
                        laterId))
                .isFalse();
    }

    @Test
    void mutedTypeSuppressesCreateUntilReEnabledWhileSystemNotificationsStillDeliver() {
        String creator = UUID.randomUUID().toString();
        String actor = UUID.randomUUID().toString();
        String video = UUID.randomUUID().toString();

        notifications.setPreference(creator, "NEW_LIKE", false);
        assertThat(notifications.create(
                        creator, "NEW_LIKE", "Someone liked your video.", video, "like:m1:" + video, null, actor))
                .isFalse();
        assertThat(count(creator)).isZero();

        notifications.create(creator, "MODERATION_REJECTED", "Your video was rejected.", video);
        assertThat(count(creator)).isEqualTo(1);

        notifications.setPreference(creator, "NEW_LIKE", true);
        assertThat(notifications.create(
                        creator, "NEW_LIKE", "Someone liked your video.", video, "like:m2:" + video, null, actor))
                .isTrue();
        assertThat(count(creator)).isEqualTo(2);
    }

    @Test
    void actorNameIsResolvedOnReadReflectingRenamesAndRestrictedAccounts() {
        String creator = UUID.randomUUID().toString();
        UUID actorId = UUID.randomUUID();
        String video = UUID.randomUUID().toString();
        String handle = "u" + actorId.toString().replace("-", "").substring(0, 10);

        jdbc.update(
                "INSERT INTO account.account (account_id, email, password_hash, password_changed_at, display_name,"
                        + " handle, handle_lower, state, roles, aggregate_version, created_at, updated_at)"
                        + " VALUES (?, ?, 'hash', now(), 'Old Name', ?, ?, 'ACTIVE', 'USER', 0, now(), now())",
                actorId,
                handle + "@example.com",
                handle,
                handle);

        assertThat(notifications.create(
                        creator,
                        "NEW_LIKE",
                        "Someone liked your video.",
                        video,
                        "like:actor:" + video,
                        null,
                        actorId.toString()))
                .isTrue();

        var firstRead = notifications.listForRecipient(creator, null, 0).items().get(0);
        assertThat(firstRead.actorId()).isEqualTo(actorId.toString());
        assertThat(firstRead.actorDisplayName()).isEqualTo("Old Name");
        assertThat(firstRead.message()).isEqualTo("Old Name liked your video.");

        jdbc.update("UPDATE account.account SET display_name = 'New Name' WHERE account_id = ?", actorId);
        var afterRename = notifications.listForRecipient(creator, null, 0).items().get(0);
        assertThat(afterRename.actorDisplayName()).isEqualTo("New Name");
        assertThat(afterRename.message()).isEqualTo("New Name liked your video.");

        jdbc.update("UPDATE account.account SET state = 'RESTRICTED' WHERE account_id = ?", actorId);
        var afterRestrict = notifications.listForRecipient(creator, null, 0).items().get(0);
        assertThat(afterRestrict.actorDisplayName()).isNull();
        assertThat(afterRestrict.message()).isEqualTo("Someone liked your video.");
    }

    @Test
    void anAppealDenialWithA500CharacterReasonPersistsWithoutOverflowingMessage() {
        String creator = UUID.randomUUID().toString();
        String video = UUID.randomUUID().toString();
        String fullMessage = "Your appeal was denied: " + "r".repeat(500);

        assertThat(fullMessage).hasSize(524);
        notifications.create(creator, "APPEAL_DENIED", fullMessage, video);

        var items = notifications.listForRecipient(creator, null, 0).items();
        assertThat(items).hasSize(1);
        assertThat(items.get(0).message()).isEqualTo(fullMessage);
    }

    private void insertRow(UUID id, String recipient, String type, java.time.Instant createdAt) {
        jdbc.update(
                "INSERT INTO notification.notification ("
                        + "notification_id, recipient_account_id, type, message, read, aggregate_version,"
                        + " created_at, updated_at) VALUES (?, ?::uuid, ?, 'msg', false, 0, ?, ?)",
                id,
                recipient,
                type,
                java.sql.Timestamp.from(createdAt),
                java.sql.Timestamp.from(createdAt));
    }

    private static void assertLockTimeout(Throwable thrown) {
        assertThat(thrown).isNotNull();
        SQLException sqlEx = findSqlException(thrown);
        assertThat(sqlEx == null ? null : sqlEx.getSQLState()).isEqualTo("55P03");
    }

    private static SQLException findSqlException(Throwable thrown) {
        Throwable current = thrown;
        while (current != null) {
            if (current instanceof SQLException sqlEx) {
                return sqlEx;
            }
            current = current.getCause();
        }
        return null;
    }

    private long count(String recipient) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM notification.notification WHERE recipient_account_id = ?::uuid", Long.class, recipient);
    }
}
