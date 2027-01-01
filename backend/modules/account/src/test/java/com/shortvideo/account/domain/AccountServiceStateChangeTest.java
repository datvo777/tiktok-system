package com.shortvideo.account.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.shortvideo.account.api.AccountState;
import com.shortvideo.shared.audit.AdminActionRecorder;
import com.shortvideo.shared.outbox.OutboxWriter;
import com.shortvideo.shared.revocation.DurableRevocationReader;
import com.shortvideo.shared.revocation.DurableRevocationWriter;
import com.shortvideo.shared.security.CredentialFreshnessCache;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;

class AccountServiceStateChangeTest {

    private final AccountJpaRepository repository = mock(AccountJpaRepository.class);
    private final OutboxWriter outbox = mock(OutboxWriter.class);
    private final DurableRevocationWriter revocationWriter = mock(DurableRevocationWriter.class);
    private final AdminActionRecorder auditRecorder = mock(AdminActionRecorder.class);
    private final AccountService service = new AccountService(
            repository,
            mock(PasswordEncoder.class),
            outbox,
            revocationWriter,
            mock(DurableRevocationReader.class),
            mock(CredentialFreshnessCache.class),
            auditRecorder,
            mock(PlatformTransactionManager.class));

    private final UUID actorId = UUID.randomUUID();
    private final UUID targetId = UUID.randomUUID();

    @Test
    void suspendingNonAdminLocksTargetRowOnceWithoutTouchingAdminGuard() {
        AccountEntity user = new AccountEntity(targetId, "u@b.c", "hash", "User", "user1", "USER");
        when(repository.findByIdForUpdate(targetId)).thenReturn(Optional.of(user));
        when(repository.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));

        var view = service.changeState(targetId.toString(), AccountState.SUSPENDED, "spam", actorId.toString());

        assertThat(view.state()).isEqualTo(AccountState.SUSPENDED);
        verify(repository).findByIdForUpdate(targetId);
        verify(repository, never()).acquireActiveAdminGuardLock();
        verify(repository, never()).existsAnotherActiveAdmin(any());
    }

    @Test
    void suspendingActiveAdminAcquiresAdvisoryLockBeforeCheckingForAnotherActiveAdmin() {
        AccountEntity admin = new AccountEntity(targetId, "a@b.c", "hash", "Admin", "adm1", "user, admin ");
        when(repository.findByIdForUpdate(targetId)).thenReturn(Optional.of(admin));
        when(repository.existsAnotherActiveAdmin(targetId)).thenReturn(true);
        when(repository.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));

        var view = service.changeState(targetId.toString(), AccountState.SUSPENDED, "policy", actorId.toString());

        assertThat(view.state()).isEqualTo(AccountState.SUSPENDED);
        InOrder order = inOrder(repository);
        order.verify(repository).findByIdForUpdate(targetId);
        order.verify(repository).acquireActiveAdminGuardLock();
        order.verify(repository).existsAnotherActiveAdmin(targetId);
        order.verify(repository).saveAndFlush(admin);
    }

    @Test
    void suspendingLastActiveAdminFailsWithoutSaving() {
        AccountEntity admin = new AccountEntity(targetId, "a@b.c", "hash", "Admin", "adm1", "USER,ADMIN");
        when(repository.findByIdForUpdate(targetId)).thenReturn(Optional.of(admin));
        when(repository.existsAnotherActiveAdmin(targetId)).thenReturn(false);

        assertThatThrownBy(() ->
                        service.changeState(targetId.toString(), AccountState.SUSPENDED, "lockout", actorId.toString()))
                .isInstanceOf(AccountExceptions.CannotSuspendLastAdmin.class);

        InOrder order = inOrder(repository);
        order.verify(repository).findByIdForUpdate(targetId);
        order.verify(repository).acquireActiveAdminGuardLock();
        order.verify(repository).existsAnotherActiveAdmin(targetId);
        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    void suspendingAlreadySuspendedAccountIsANoOp() {
        AccountEntity user = new AccountEntity(targetId, "u@b.c", "hash", "User", "user1", "USER");
        user.transitionTo(AccountState.SUSPENDED);
        when(repository.findByIdForUpdate(targetId)).thenReturn(Optional.of(user));

        var view = service.changeState(targetId.toString(), AccountState.SUSPENDED, "duplicate", actorId.toString());

        assertThat(view.state()).isEqualTo(AccountState.SUSPENDED);
        verify(repository, never()).saveAndFlush(any());
        verify(outbox, never()).append(any());
        verify(revocationWriter, never()).activate(any());
        verify(auditRecorder, never()).record(any());
    }

    @Test
    void escalatingRestrictedAccountToSuspendedStillTransitions() {
        AccountEntity user = new AccountEntity(targetId, "u@b.c", "hash", "User", "user1", "USER");
        user.transitionTo(AccountState.RESTRICTED);
        when(repository.findByIdForUpdate(targetId)).thenReturn(Optional.of(user));
        when(repository.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));

        var view = service.changeState(targetId.toString(), AccountState.SUSPENDED, "escalate", actorId.toString());

        assertThat(view.state()).isEqualTo(AccountState.SUSPENDED);
        verify(repository).saveAndFlush(user);
        verify(outbox).append(any());
        verify(revocationWriter).activate(any());
        verify(auditRecorder).record(any());
    }
}
