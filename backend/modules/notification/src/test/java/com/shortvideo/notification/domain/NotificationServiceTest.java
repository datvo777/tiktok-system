package com.shortvideo.notification.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.shortvideo.shared.outbox.OutboxWriter;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Existence non-disclosure: a caller marking someone else's notification as
 * read must see exactly what they would see for a notification id that does
 * not exist at all.
 */
class NotificationServiceTest {

    @Test
    void nonRecipientAndMissingNotificationProduceTheIdenticalNotFoundResponse() {
        NotificationJpaRepository repository = mock(NotificationJpaRepository.class);
        NotificationService service = new NotificationService(repository, null);

        UUID existingNotificationId = UUID.randomUUID();
        UUID recipientId = UUID.randomUUID();
        String otherCaller = UUID.randomUUID().toString();
        when(repository.findById(existingNotificationId))
                .thenReturn(Optional.of(
                        new NotificationEntity(existingNotificationId, recipientId, "LIKE", "msg", null)));

        UUID missingNotificationId = UUID.randomUUID();
        when(repository.findById(missingNotificationId)).thenReturn(Optional.empty());

        Throwable nonRecipient = catchThrowable(
                () -> service.markRead(existingNotificationId.toString(), otherCaller));
        Throwable notFound = catchThrowable(
                () -> service.markRead(missingNotificationId.toString(), otherCaller));

        assertThat(nonRecipient).isInstanceOf(NotificationExceptions.NotificationNotFound.class);
        assertThat(notFound).isInstanceOf(NotificationExceptions.NotificationNotFound.class);
        assertThat(nonRecipient.getMessage()).isEqualTo(notFound.getMessage());
    }

    @Test
    void aNotificationWhoseKeyAlreadyExistsForTheRecipientIsNotCreatedAgain() {
        NotificationJpaRepository repository = mock(NotificationJpaRepository.class);
        OutboxWriter outbox = mock(OutboxWriter.class);
        NotificationService service = new NotificationService(repository, outbox);
        UUID recipient = UUID.randomUUID();
        when(repository.insertIfAbsent(any(), eq(recipient), eq("NEW_LIKE"), eq("msg"), eq(null), eq("like:a:b"), eq(null), any()))
                .thenReturn(0);

        boolean created = service.create(recipient.toString(), "NEW_LIKE", "msg", null, "like:a:b");

        assertThat(created).isFalse();
        verify(repository, never()).saveAndFlush(any());
        verify(outbox, never()).append(any());
    }
}
