package com.shortvideo.account.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.shortvideo.account.api.AccountState;
import com.shortvideo.shared.audit.AdminActionRecorder;
import com.shortvideo.shared.events.EventEnvelope;
import com.shortvideo.shared.events.EventTypes;
import com.shortvideo.shared.outbox.OutboxWriter;
import com.shortvideo.shared.revocation.DurableRevocationReader;
import com.shortvideo.shared.revocation.DurableRevocationWriter;
import com.shortvideo.shared.security.CredentialFreshnessCache;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;

/** Search copies the display name and handle, so changing either has to be announced. */
class AccountServiceProfileEventTest {

    private final AccountJpaRepository repository = mock(AccountJpaRepository.class);
    private final OutboxWriter outbox = mock(OutboxWriter.class);
    private final PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
    private final AccountService service = new AccountService(
            repository,
            passwordEncoder,
            outbox,
            mock(DurableRevocationWriter.class),
            mock(DurableRevocationReader.class),
            mock(CredentialFreshnessCache.class),
            mock(AdminActionRecorder.class),
            mock(PlatformTransactionManager.class));

    private final UUID id = UUID.randomUUID();
    private final AccountEntity account = new AccountEntity(id, "a@b.c", "hash", "Old Name", "oldhandle", "USER");

    private void accountExists() {
        when(repository.findById(id)).thenReturn(Optional.of(account));
        when(repository.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));
    }

    @SuppressWarnings("unchecked")
    private EventEnvelope<Object> appended() {
        ArgumentCaptor<EventEnvelope<Object>> captor = ArgumentCaptor.forClass(EventEnvelope.class);
        verify(outbox).append(captor.capture());
        return captor.getValue();
    }

    @Test
    void aRenameEmitsAProfileChangedEventWithTheNewName() {
        accountExists();

        service.updateProfile(id.toString(), "New Name", null);

        var event = appended();
        assertThat(event.eventType()).isEqualTo(EventTypes.ACCOUNT_PROFILE_CHANGED);
        assertThat(event.aggregateId()).isEqualTo(id.toString());
        assertThat(event.payload())
                .isEqualTo(new AccountEvents.AccountProfileChanged(id.toString(), "New Name", "oldhandle", 0L));
    }

    @Test
    void aNewHandleEmitsAProfileChangedEventWithTheNewHandle() {
        accountExists();
        when(repository.existsByHandleLower("newhandle")).thenReturn(false);

        service.changeHandle(id.toString(), "newhandle");

        assertThat(appended().payload())
                .isEqualTo(new AccountEvents.AccountProfileChanged(id.toString(), "Old Name", "newhandle", 0L));
    }

    @Test
    void savingTheSameValuesAgainEmitsNothing() {
        accountExists();

        service.updateProfile(id.toString(), "Old Name", null);
        service.changeHandle(id.toString(), "oldhandle");

        verify(outbox, never()).append(any());
    }

    @Test
    void aHandleLostToARaceStaysATakenUsernameAndEmitsNothing() {
        when(repository.findById(id)).thenReturn(Optional.of(account));
        when(repository.saveAndFlush(any())).thenThrow(new DataIntegrityViolationException("account_handle_key"));

        assertThatThrownBy(() -> service.changeHandle(id.toString(), "newhandle"))
                .isInstanceOf(AccountExceptions.InvalidHandle.class);

        verify(outbox, never()).append(any());
    }

    @Test
    void nonActiveAccountCannotUpdateProfileHandleOrPassword() {
        account.transitionTo(AccountState.SUSPENDED);
        when(repository.findById(id)).thenReturn(Optional.of(account));

        assertThatThrownBy(() -> service.updateProfile(id.toString(), "New Name", null))
                .isInstanceOf(AccountExceptions.AccountNotActive.class);
        assertThatThrownBy(() -> service.changeHandle(id.toString(), "newhandle"))
                .isInstanceOf(AccountExceptions.AccountNotActive.class);
        assertThatThrownBy(() -> service.changePassword(id.toString(), "old-pass", "new-password-123"))
                .isInstanceOf(AccountExceptions.AccountNotActive.class);

        verify(repository, never()).existsByHandleLower(any());
        verify(passwordEncoder, never()).matches(any(), any());
        verify(repository, never()).saveAndFlush(any());
        verify(outbox, never()).append(any());
    }
}
