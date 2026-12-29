package com.shortvideo.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.shortvideo.notification.domain.CommentReference;
import com.shortvideo.notification.domain.NotificationService;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/** A notification with a dedupe key is created once per recipient and key, against real PostgreSQL. */
class NotificationDedupeIT extends AbstractDatabaseIT {

    @Autowired NotificationService notifications;
    @Autowired JdbcTemplate jdbc;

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

    private long count(String recipient) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM notification.notification WHERE recipient_account_id = ?::uuid", Long.class, recipient);
    }
}
