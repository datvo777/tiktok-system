package com.shortvideo.notification.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.shortvideo.account.api.AccountDirectory;
import com.shortvideo.account.api.AccountState;
import com.shortvideo.account.api.AccountView;
import com.shortvideo.shared.outbox.OutboxWriter;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.data.domain.Pageable;

/**
 * Unit tests for {@link NotificationService}: non-disclosure, deduplication, comment retraction,
 * bounded mark-all-read, read-time actor resolution, and notification preferences.
 */
class NotificationServiceTest {

    @Test
    void nonRecipientAndMissingNotificationProduceTheIdenticalNotFoundResponse() {
        NotificationJpaRepository repository = mock(NotificationJpaRepository.class);
        AccountDirectory accounts = mock(AccountDirectory.class);
        NotificationService service = new NotificationService(repository, null, accounts);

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
        AccountDirectory accounts = mock(AccountDirectory.class);
        NotificationService service = new NotificationService(repository, outbox, accounts);
        UUID recipient = UUID.randomUUID();
        when(repository.insertIfAbsent(
                        any(), eq(recipient), eq("NEW_LIKE"), eq("msg"), eq(null), eq(null), eq("like:a:b"), eq(null), any()))
                .thenReturn(0);

        boolean created = service.create(recipient.toString(), "NEW_LIKE", "msg", null, "like:a:b");

        assertThat(created).isFalse();
        verify(repository, never()).saveAndFlush(any());
        verify(outbox, never()).append(any());
    }

    @Test
    void aCommentAlreadyRemovedIsNotCreatedOrRestored() {
        NotificationJpaRepository repository = mock(NotificationJpaRepository.class);
        OutboxWriter outbox = mock(OutboxWriter.class);
        AccountDirectory accounts = mock(AccountDirectory.class);
        NotificationService service = new NotificationService(repository, outbox, accounts);
        UUID recipient = UUID.randomUUID();
        UUID commentId = UUID.randomUUID();
        when(repository.anyRemovedComment(List.of(commentId))).thenReturn(true);

        boolean created = service.create(
                recipient.toString(),
                "NEW_COMMENT",
                "msg",
                UUID.randomUUID().toString(),
                "comment:a:v:1",
                new CommentReference(commentId.toString(), null));

        assertThat(created).isFalse();
        verify(repository, never()).insertIfAbsent(any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(repository, never()).lockByDedupeKey(any(), any());
        verify(repository, never()).restoreRetracted(any(), any());
        verify(outbox, never()).append(any());
    }

    @Test
    void aReplyUnderARemovedParentIsNotCreated() {
        NotificationJpaRepository repository = mock(NotificationJpaRepository.class);
        OutboxWriter outbox = mock(OutboxWriter.class);
        AccountDirectory accounts = mock(AccountDirectory.class);
        NotificationService service = new NotificationService(repository, outbox, accounts);
        UUID recipient = UUID.randomUUID();
        UUID replyId = UUID.randomUUID();
        UUID parentId = UUID.randomUUID();
        when(repository.anyRemovedComment(any())).thenReturn(true);

        boolean created = service.create(
                recipient.toString(),
                "COMMENT_REPLY",
                "msg",
                UUID.randomUUID().toString(),
                "reply:a:p:1",
                new CommentReference(replyId.toString(), parentId.toString()));

        assertThat(created).isFalse();
        InOrder order = inOrder(repository);
        order.verify(repository).setLockTimeout();
        order.verify(repository, times(2)).lockComment(any());
        verify(repository).lockComment(replyId);
        verify(repository).lockComment(parentId);
        verify(repository, never()).insertIfAbsent(any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(outbox, never()).append(any());
    }

    @Test
    void retractForCommentRecordsTheRemovalEvenWhenNoNotificationExistsYet() {
        NotificationJpaRepository repository = mock(NotificationJpaRepository.class);
        AccountDirectory accounts = mock(AccountDirectory.class);
        NotificationService service = new NotificationService(repository, null, accounts);
        UUID removed = UUID.randomUUID();
        when(repository.lockAbout(removed)).thenReturn(List.of());

        service.retractForComment(removed.toString());

        InOrder order = inOrder(repository);
        order.verify(repository).setLockTimeout();
        order.verify(repository).lockComment(removed);
        order.verify(repository).recordRemovedComment(removed);
        verify(repository, never()).removeComment(any());
        verify(repository, never()).repointOrRetract(any(), any());
    }

    @Test
    void markAllReadRoutesToTheMatchingWatermarkQueryAndRejectsIdWithoutTimestamp() {
        NotificationJpaRepository repository = mock(NotificationJpaRepository.class);
        AccountDirectory accounts = mock(AccountDirectory.class);
        NotificationService service = new NotificationService(repository, null, accounts);
        UUID recipient = UUID.randomUUID();
        Instant cutoff = Instant.parse("2026-12-29T10:00:00Z");
        UUID cutoffId = UUID.randomUUID();

        when(repository.markAllRead(eq(recipient), any())).thenReturn(5);
        when(repository.markAllReadUpTo(eq(recipient), eq(cutoff), any())).thenReturn(3);
        when(repository.markAllReadUpToPosition(eq(recipient), eq(cutoff), eq(cutoffId), any())).thenReturn(2);

        assertThat(service.markAllRead(recipient.toString())).isEqualTo(5);
        assertThat(service.markAllRead(recipient.toString(), cutoff, null)).isEqualTo(3);
        assertThat(service.markAllRead(recipient.toString(), cutoff, cutoffId)).isEqualTo(2);
        assertThatThrownBy(() -> service.markAllRead(recipient.toString(), null, cutoffId))
                .isInstanceOf(NotificationExceptions.InvalidRequest.class);
    }

    @Test
    void listForRecipientRendersCurrentActorNameAndMasksRestrictedAccounts() {
        NotificationJpaRepository repository = mock(NotificationJpaRepository.class);
        AccountDirectory accounts = mock(AccountDirectory.class);
        NotificationService service = new NotificationService(repository, null, accounts);

        UUID recipient = UUID.randomUUID();
        UUID activeActor = UUID.randomUUID();
        UUID restrictedActor = UUID.randomUUID();

        NotificationEntity fromActive = new NotificationEntity(
                UUID.randomUUID(), recipient, NotificationTypes.NEW_LIKE, "Someone liked your video.", UUID.randomUUID());
        fromActive.triggeredBy(activeActor);

        NotificationEntity fromRestricted = new NotificationEntity(
                UUID.randomUUID(),
                recipient,
                NotificationTypes.NEW_FOLLOWER,
                "Someone followed you.",
                null);
        fromRestricted.triggeredBy(restrictedActor);

        NotificationEntity moderation = new NotificationEntity(
                UUID.randomUUID(), recipient, "MODERATION_REJECTED", "Your video was rejected: spam", UUID.randomUUID());

        when(repository.findByRecipientAccountIdAndRetractedAtIsNullOrderByCreatedAtDescNotificationIdDesc(
                        eq(recipient), any(Pageable.class)))
                .thenReturn(List.of(fromActive, fromRestricted, moderation));
        when(repository.countByRecipientAccountIdAndReadIsFalseAndRetractedAtIsNull(recipient)).thenReturn(3L);
        when(accounts.findAll(any())).thenReturn(Map.of(
                activeActor.toString(),
                new AccountView(
                        activeActor.toString(), "Renamed Alice", "alice", null, AccountState.ACTIVE, 2L, Instant.now()),
                restrictedActor.toString(),
                new AccountView(
                        restrictedActor.toString(),
                        "Hidden Bob",
                        "bob",
                        null,
                        AccountState.RESTRICTED,
                        3L,
                        Instant.now())));

        NotificationService.NotificationPage page = service.listForRecipient(recipient.toString(), null, 0);

        verify(accounts, times(1)).findAll(any());
        assertThat(page.items()).hasSize(3);
        assertThat(page.items().get(0).actorId()).isEqualTo(activeActor.toString());
        assertThat(page.items().get(0).actorDisplayName()).isEqualTo("Renamed Alice");
        assertThat(page.items().get(0).message()).isEqualTo("Renamed Alice liked your video.");
        assertThat(page.items().get(1).actorId()).isEqualTo(restrictedActor.toString());
        assertThat(page.items().get(1).actorDisplayName()).isNull();
        assertThat(page.items().get(1).message()).isEqualTo("Someone followed you.");
        assertThat(page.items().get(2).actorId()).isNull();
        assertThat(page.items().get(2).message()).isEqualTo("Your video was rejected: spam");
    }

    @Test
    void mutedSocialTypeIsSkippedWithoutInsertingOrEmittingOutbox() {
        NotificationJpaRepository repository = mock(NotificationJpaRepository.class);
        OutboxWriter outbox = mock(OutboxWriter.class);
        AccountDirectory accounts = mock(AccountDirectory.class);
        NotificationService service = new NotificationService(repository, outbox, accounts);

        UUID recipient = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        when(repository.isTypeMuted(recipient, NotificationTypes.NEW_LIKE)).thenReturn(true);

        boolean created = service.create(
                recipient.toString(),
                NotificationTypes.NEW_LIKE,
                "Someone liked your video.",
                UUID.randomUUID().toString(),
                "like:a:b",
                null,
                actor.toString());

        assertThat(created).isFalse();
        verify(repository, never()).insertIfAbsent(any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(repository, never()).saveAndFlush(any());
        verify(outbox, never()).append(any());
    }

    @Test
    void setPreferenceRejectsNonMutableSystemTypes() {
        NotificationJpaRepository repository = mock(NotificationJpaRepository.class);
        AccountDirectory accounts = mock(AccountDirectory.class);
        NotificationService service = new NotificationService(repository, null, accounts);

        assertThatThrownBy(() -> service.setPreference(UUID.randomUUID().toString(), "MODERATION_REJECTED", false))
                .isInstanceOf(NotificationExceptions.InvalidRequest.class);
        verify(repository, never()).setTypeMuted(any(), any(), any(Boolean.class), any());
    }
}
