package com.shortvideo.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.shortvideo.notification.domain.NotificationService;
import java.util.UUID;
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

    private long count(String recipient) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM notification.notification WHERE recipient_account_id = ?::uuid", Long.class, recipient);
    }
}
