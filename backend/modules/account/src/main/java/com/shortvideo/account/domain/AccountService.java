package com.shortvideo.account.domain;

import com.shortvideo.account.api.AccountDirectory;
import com.shortvideo.account.api.AccountState;
import com.shortvideo.account.api.AccountView;
import com.shortvideo.shared.audit.AdminAction;
import com.shortvideo.shared.audit.AdminActionRecorder;
import com.shortvideo.shared.audit.AuditActions;
import com.shortvideo.shared.audit.AuditTargets;
import com.shortvideo.shared.events.AggregateTypes;
import com.shortvideo.shared.events.EventEnvelope;
import com.shortvideo.shared.events.EventTypes;
import com.shortvideo.shared.outbox.OutboxWriter;
import com.shortvideo.shared.revocation.DurableRevocationReader;
import com.shortvideo.shared.revocation.DurableRevocationWriter;
import com.shortvideo.shared.revocation.RevocationClearCommand;
import com.shortvideo.shared.revocation.RevocationCommand;
import com.shortvideo.shared.revocation.RevocationSubject;
import com.shortvideo.shared.security.CredentialFreshnessCache;
import com.shortvideo.shared.security.RoleParser;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.MDC;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class AccountService implements AccountDirectory {

    private static final String PRODUCER = "short-video-backend";
    private static final String MODULE = "account";
    private static final String DEFAULT_ROLES = "USER";

    /**
     * Compared against when the email is unknown, so a failed login costs the same
     * work either way and does not leak which addresses are registered.
     */
    private static final String DUMMY_HASH =
            "$2a$10$7EqJtq98hPqEX7fNZaFWoOa8Nnhz1kFPqTBGvE0Y9WQ0v3wq1nJ8u";

    /** Revocation source type for an account suspension (brief section 16). */
    private static final com.shortvideo.shared.revocation.RevocationSource SUSPENSION_SOURCE = com.shortvideo.shared.revocation.RevocationSource.ACCOUNT_SUSPENSION;

    private final AccountJpaRepository repository;
    private final PasswordEncoder passwordEncoder;
    private final OutboxWriter outboxWriter;
    private final DurableRevocationWriter revocationWriter;
    private final DurableRevocationReader revocationReader;
    private final CredentialFreshnessCache credentialFreshnessCache;
    private final AdminActionRecorder auditRecorder;
    private final TransactionTemplate transactions;

    public AccountService(
            AccountJpaRepository repository,
            PasswordEncoder passwordEncoder,
            OutboxWriter outboxWriter,
            DurableRevocationWriter revocationWriter,
            DurableRevocationReader revocationReader,
            CredentialFreshnessCache credentialFreshnessCache,
            AdminActionRecorder auditRecorder,
            PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.passwordEncoder = passwordEncoder;
        this.outboxWriter = outboxWriter;
        this.revocationWriter = revocationWriter;
        this.revocationReader = revocationReader;
        this.credentialFreshnessCache = credentialFreshnessCache;
        this.auditRecorder = auditRecorder;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /**
     * BCrypt at cost 10 is ~100ms of pure CPU. Doing it inside a transaction pins a
     * pooled connection for that whole time while performing no database work, so
     * twenty concurrent registrations would hold the entire default pool doing
     * nothing. The hash is computed first, then a transaction is opened around the
     * writes that actually need one.
     *
     * <p>{@code TransactionTemplate} rather than a second {@code @Transactional}
     * method on this class: a self-invoked call does not pass through the proxy, so
     * the annotation would be silently ignored and the outbox insert would no longer
     * commit atomically with the account row.
     */
    public AccountView register(String rawEmail, String rawPassword, String displayName) {
        String email = Emails.normalise(rawEmail);
        String passwordHash = passwordEncoder.encode(rawPassword);
        String trimmedName = displayName.trim();

        return transactions.execute(status -> {
            if (repository.existsByEmail(email)) {
                throw new AccountExceptions.EmailAlreadyRegistered("Email is already registered");
            }

            UUID accountId = UUID.randomUUID();
            AccountEntity account = new AccountEntity(
                    accountId,
                    email,
                    passwordHash,
                    trimmedName,
                    allocateHandle(Handles.suggestFrom(trimmedName, accountId.toString())),
                    DEFAULT_ROLES);
            try {
                // Flush so the entity holds its assigned aggregate version before
                // the event is written; the outbox unique constraint is keyed on
                // that version. The flush also surfaces a lost race here, while it
                // can still be translated, rather than at commit.
                AccountEntity saved = repository.saveAndFlush(account);
                appendStateEvent(saved, EventTypes.ACCOUNT_REGISTERED, "registration");
                return toView(saved);
            } catch (DataIntegrityViolationException raceLost) {
                // Both existsByEmail above and allocateHandle's own check are
                // check-then-act with no lock, so two concurrent registrations can
                // collide on either account_email_key or account_handle_key; without
                // translating the constraint here, either race surfaces as a 500
                // instead of the sequential case's 409/422.
                if ("account_handle_key".equals(rootConstraintName(raceLost))) {
                    throw new AccountExceptions.InvalidHandle("That username is taken");
                }
                throw new AccountExceptions.EmailAlreadyRegistered("Email is already registered");
            }
        });
    }

    private static String rootConstraintName(DataIntegrityViolationException ex) {
        Throwable cause = ex.getMostSpecificCause();
        if (cause instanceof org.hibernate.exception.ConstraintViolationException hibernateCause) {
            return hibernateCause.getConstraintName();
        }
        return null;
    }

    /**
     * Verifies the password outside any transaction, for the reason given on
     * {@link #register}. The lookup is a single query and Spring Data already wraps
     * repository reads in their own transaction, so none is needed here.
     */
    public AccountEntity authenticate(String rawEmail, String rawPassword) {
        Optional<AccountEntity> candidate = repository.findByEmail(Emails.normalise(rawEmail));

        if (candidate.isEmpty()) {
            // Same work either way, so a failed login does not leak which addresses
            // are registered through its response time.
            passwordEncoder.matches(rawPassword, DUMMY_HASH);
            throw new AccountExceptions.InvalidCredentials("Invalid email or password");
        }

        AccountEntity account = candidate.get();
        if (!passwordEncoder.matches(rawPassword, account.getPasswordHash())) {
            throw new AccountExceptions.InvalidCredentials("Invalid email or password");
        }
        if (account.getState() != AccountState.ACTIVE) {
            throw new AccountExceptions.AccountNotActive("Account is not active");
        }
        return account;
    }

    @Transactional
    public AccountView changeState(String accountId, AccountState next, String reason, String actorAccountId) {
        return applyStateChange(accountId, next, reason, actorAccountId, null);
    }

    /**
     * Reinstates a suspended or restricted account only when the caller's
     * {@code expectedBlockingVersion} matches the active revocation record, so a
     * stale admin view cannot clear a newer suspension.
     */
    @Transactional
    public AccountView reinstate(String accountId, String reason, String actorAccountId, long expectedBlockingVersion) {
        return applyStateChange(accountId, AccountState.ACTIVE, reason, actorAccountId, expectedBlockingVersion);
    }

    private AccountView applyStateChange(
            String accountId,
            AccountState next,
            String reason,
            String actorAccountId,
            Long expectedBlockingVersion) {
        UUID targetId = parseId(accountId);
        if (next != AccountState.ACTIVE && targetId.toString().equals(actorAccountId)) {
            throw new AccountExceptions.CannotSuspendSelf("You cannot suspend or restrict your own account");
        }

        // Lock ordering: for a restrictive change targeting an admin, lock every active
        // admin row in ascending account_id order before loading the target entity. That
        // prevents both mutual-suspension deadlocks and the two-admins-suspend-each-other
        // race, and the row lock ensures a concurrent profile/password write does not
        // make a suspension fail with 409.
        List<UUID> lockedActiveAdmins = null;
        if (next != AccountState.ACTIVE) {
            String rawRoles = repository
                    .findRolesByAccountId(targetId)
                    .orElseThrow(() -> new AccountExceptions.AccountNotFound("No such account"));
            if (RoleParser.parse(rawRoles).contains("ADMIN")) {
                lockedActiveAdmins = repository.lockActiveAdminIds();
            }
        }

        AccountEntity account = repository
                .findByIdForUpdate(targetId)
                .orElseThrow(() -> new AccountExceptions.AccountNotFound("No such account"));

        if (next != AccountState.ACTIVE
                && account.getState() == AccountState.ACTIVE
                && rolesOf(account).contains("ADMIN")) {
            if (lockedActiveAdmins == null) {
                // Target became an admin between the scalar role check and acquiring the row lock;
                // refuse rather than locking the admin set out of order.
                throw new ObjectOptimisticLockingFailureException(AccountEntity.class, targetId);
            }
            boolean anotherActiveAdminExists = lockedActiveAdmins.stream().anyMatch(id -> !id.equals(targetId));
            if (!anotherActiveAdminExists) {
                throw new AccountExceptions.CannotSuspendLastAdmin("Cannot suspend or restrict the last active admin");
            }
        }

        if (next == AccountState.ACTIVE && account.getState() == AccountState.ACTIVE) {
            return toView(account);
        }

        long previousVersion = account.getAggregateVersion();
        account.transitionTo(next);
        AccountEntity saved = repository.saveAndFlush(account);

        String eventType = next == AccountState.ACTIVE
                ? EventTypes.ACCOUNT_REINSTATED
                : EventTypes.ACCOUNT_SUSPENDED;
        appendStateEvent(saved, eventType, reason);

        // Restrictive changes must fail closed and take effect immediately (Rule 8,
        // brief section 16); permissive changes may clear only their own source.
        if (next == AccountState.ACTIVE) {
            long versionToClear = expectedBlockingVersion != null ? expectedBlockingVersion : previousVersion;
            revocationWriter.clear(new RevocationClearCommand(
                    RevocationSubject.ACCOUNT, saved.getAccountId().toString(), SUSPENSION_SOURCE, versionToClear));
        } else {
            revocationWriter.activate(new RevocationCommand(
                    RevocationSubject.ACCOUNT,
                    saved.getAccountId().toString(),
                    SUSPENSION_SOURCE,
                    saved.getAggregateVersion(),
                    reason));
        }

        auditRecorder.record(AdminAction.of(
                actorAccountId,
                next == AccountState.ACTIVE ? AuditActions.ACCOUNT_REINSTATED : AuditActions.ACCOUNT_SUSPENDED,
                AuditTargets.ACCOUNT,
                saved.getAccountId().toString(),
                reason));

        return toView(saved);
    }

    /** Admin search by email substring, newest accounts first. */
    @Transactional(readOnly = true)
    public List<AdminAccountView> search(String emailFragment, int limit) {
        List<AccountEntity> rows = repository.findByEmailContainingIgnoreCaseOrderByCreatedAtDesc(
                Emails.normalise(emailFragment), PageRequest.of(0, limit));
        List<String> ids = rows.stream().map(a -> a.getAccountId().toString()).toList();
        Map<String, Long> blockingVersions =
                revocationReader.activeBlockingVersions(RevocationSubject.ACCOUNT, SUSPENSION_SOURCE, ids);
        return rows.stream()
                .map(a -> {
                    String id = a.getAccountId().toString();
                    return new AdminAccountView(
                            id, a.getEmail(), a.getDisplayName(), a.getState(), rolesOf(a), a.getCreatedAt(), blockingVersions.get(id));
                })
                .toList();
    }

    /**
     * Finds a free handle near {@code stem}.
     *
     * <p>Registration does not stop to make someone invent a second name, so this
     * derives one from their display name and appends a number if it is taken.
     * The loop is bounded: past that, fall back to something derived from a fresh
     * random id, which collides only if the same UUID prefix is drawn twice.
     *
     * <p>This is a best-effort reservation, not a lock. The unique index is what
     * actually guarantees uniqueness, and {@link #register} translates the
     * resulting constraint violation — checking here only keeps the common case
     * from reaching the database as an error.
     */
    private String allocateHandle(String stem) {
        if (isAvailable(stem)) {
            return stem;
        }
        for (int suffix = 2; suffix < 1000; suffix++) {
            String candidate = Handles.withSuffix(stem, suffix);
            if (isAvailable(candidate)) {
                return candidate;
            }
        }
        return "user" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    /**
     * A candidate must be both unclaimed and not one of the platform's own
     * reserved words — {@code allocateHandle} used to check only the former, so
     * a display name of "Admin" could be auto-assigned {@code @admin} the moment
     * nobody else held it, the same identity {@link Handles#normalise} refuses
     * a person who types it by hand.
     */
    private boolean isAvailable(String handle) {
        return !Handles.isReserved(handle) && !repository.existsByHandleLower(handle);
    }

    /**
     * Changes the caller's handle.
     *
     * <p>The old handle is <em>not</em> reserved afterwards. That is a real
     * trade-off: releasing it immediately means someone can take a name a
     * well-known account just gave up and inherit their inbound links. A cooling-off
     * period is the usual answer and is deliberately not built here — it needs a
     * scheduled release and a table of its own, and doing half of it would be worse
     * than doing none.
     */
    @Transactional
    public AccountView changeHandle(String accountId, String rawHandle) {
        String handle = Handles.normalise(rawHandle);
        AccountEntity account = repository
                .findById(parseId(accountId))
                .orElseThrow(() -> new AccountExceptions.AccountNotFound("No such account"));

        if (!handle.equals(account.getHandleLower()) && repository.existsByHandleLower(handle)) {
            throw new AccountExceptions.InvalidHandle("That username is taken");
        }
        if (!account.changeHandle(handle)) {
            return toView(account);
        }
        AccountEntity saved;
        try {
            saved = repository.saveAndFlush(account);
        } catch (DataIntegrityViolationException lostRace) {
            // Someone else took it between the check above and this flush.
            throw new AccountExceptions.InvalidHandle("That username is taken");
        }
        // Outside the try: a failure writing the event is not a taken username.
        appendProfileEvent(saved);
        return toView(saved);
    }

    /** Whether a handle is well-formed and free, for a live check while typing. */
    @Transactional(readOnly = true)
    public boolean isHandleAvailable(String rawHandle, String forAccountId) {
        String handle = Handles.normalise(rawHandle);
        return repository
                .findByHandleLower(handle)
                // Your own current handle is "available" to you, so the form does
                // not tell someone their own name is taken.
                .map(existing -> existing.getAccountId().toString().equals(forAccountId))
                .orElse(true);
    }

    @Transactional(readOnly = true)
    public Optional<AccountView> findByHandle(String rawHandle) {
        String handle;
        try {
            handle = Handles.normalise(rawHandle);
        } catch (AccountExceptions.InvalidHandle malformed) {
            return Optional.empty();
        }
        return repository.findByHandleLower(handle).map(AccountService::toView);
    }

    /**
     * Updates the caller's own profile. Both fields are optional; a null one is
     * "leave it alone", which is what makes this a PATCH rather than a PUT.
     *
     * <p>No event and no version bump when nothing actually changed — resaving
     * identical values is a no-op, not a fact worth publishing.
     *
     * <p>The display name is denormalised into the search index and into comment
     * payloads, so a rename is eventually consistent there: the account row is
     * authoritative and {@link EventTypes#ACCOUNT_PROFILE_CHANGED} is what lets the
     * search index catch up. A bio-only change emits it too; consumers re-read
     * current state, so the extra event is harmless.
     */
    @Transactional
    public AccountView updateProfile(String accountId, String displayName, String bio) {
        AccountEntity account = repository
                .findById(parseId(accountId))
                .orElseThrow(() -> new AccountExceptions.AccountNotFound("No such account"));
        String trimmedName = displayName == null ? null : displayName.trim();
        if (trimmedName != null && trimmedName.isEmpty()) {
            throw new AccountExceptions.InvalidProfile("Display name cannot be blank");
        }
        if (!account.updateProfile(trimmedName, bio)) {
            return toView(account);
        }
        AccountEntity saved = repository.saveAndFlush(account);
        appendProfileEvent(saved);
        return toView(saved);
    }

    /**
     * Changes the caller's password, after proving they know the current one.
     *
     * <p>Verifying the current password is what stops a borrowed unlocked
     * session from locking the real owner out of their account — the session
     * cookie proves the browser is signed in, not that the person at the keyboard
     * is the account holder.
     */
    @Transactional
    public void changePassword(String accountId, String currentPassword, String newPassword) {
        AccountEntity account = repository
                .findById(parseId(accountId))
                .orElseThrow(() -> new AccountExceptions.AccountNotFound("No such account"));
        if (!passwordEncoder.matches(currentPassword, account.getPasswordHash())) {
            throw new AccountExceptions.InvalidCredentials("Current password is incorrect");
        }
        account.changePassword(passwordEncoder.encode(newPassword));
        AccountEntity saved = repository.saveAndFlush(account);

        // Every session token minted before this moment must stop working — the
        // DB row (just committed above, in this same transaction as the password
        // hash) is the source of truth; the Redis cache is only updated afterwards,
        // write-through, so JwtAuthenticationFilter's fast path picks it up
        // immediately instead of waiting out its own TTL.
        Instant changedAt = saved.getPasswordChangedAt();
        afterCommit(() -> credentialFreshnessCache.put(accountId, changedAt));
    }

    /** The address the account signs in with: what an authenticator app shows beside the code. */
    @Transactional(readOnly = true)
    public String emailOf(String accountId) {
        return repository
                .findById(parseId(accountId))
                .orElseThrow(() -> new AccountExceptions.AccountNotFound("No such account"))
                .getEmail();
    }

    /**
     * Re-checks the password of someone who is already signed in, before an act that changes how they sign in
     * (enrolling a second factor). A session cookie alone does not show the person at the keyboard knows it.
     *
     * @throws AccountExceptions.InvalidCredentials when it is wrong
     */
    @Transactional(readOnly = true)
    public void requirePassword(String accountId, String rawPassword) {
        AccountEntity account = repository
                .findById(parseId(accountId))
                .orElseThrow(() -> new AccountExceptions.AccountNotFound("No such account"));
        if (!passwordEncoder.matches(rawPassword, account.getPasswordHash())) {
            throw new AccountExceptions.InvalidCredentials("Current password is incorrect");
        }
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<AccountView> find(String accountId) {
        try {
            return repository.findById(parseId(accountId)).map(AccountService::toView);
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }

    /**
     * Roles as stored now, not as baked into a token. {@code /refresh} re-derives from
     * here so a changed role set stops propagating from token to token.
     */
    @Transactional(readOnly = true)
    public Optional<Set<String>> currentRoles(String accountId) {
        try {
            return repository.findById(parseId(accountId)).map(this::rolesOf);
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }

    @Override
    @Transactional(readOnly = true)
    public Map<String, AccountView> findAll(Collection<String> accountIds) {
        List<UUID> ids = accountIds.stream()
                .map(id -> {
                    try {
                        return parseId(id);
                    } catch (IllegalArgumentException malformed) {
                        // A malformed id cannot match a row; dropping it here keeps
                        // one bad value from failing the whole batch.
                        return null;
                    }
                })
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        return repository.findAllById(ids).stream()
                .map(AccountService::toView)
                .collect(java.util.stream.Collectors.toMap(AccountView::accountId, view -> view));
    }

    @Override
    @Transactional(readOnly = true)
    public Map<String, AccountView> findAllByHandle(Collection<String> handles) {
        Set<String> lowered = handles.stream()
                .map(h -> h.toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());
        if (lowered.isEmpty()) {
            return Map.of();
        }
        return repository.findAllByHandleLowerIn(lowered).stream()
                .collect(Collectors.toMap(AccountEntity::getHandleLower, AccountService::toView));
    }

    @Override
    @Transactional(readOnly = true)
    public List<String> allAccountIds(String afterAccountId, int limit) {
        PageRequest page = PageRequest.of(0, limit);
        List<AccountEntity> rows = afterAccountId == null
                ? repository.findAllByOrderByAccountIdAsc(page)
                : repository.findByAccountIdGreaterThanOrderByAccountIdAsc(parseId(afterAccountId), page);
        return rows.stream().map(a -> a.getAccountId().toString()).toList();
    }

    /**
     * {@code roles} is a free-text column, so it is parsed defensively.
     * {@code Set.of} threw {@code IllegalArgumentException} on a duplicate entry —
     * a {@code "USER,USER"} row turned every login into a 500 — and untrimmed
     * splitting turned {@code "USER, ADMIN"} into the authority {@code ROLE_ ADMIN},
     * which matches nothing and denies an apparently-correct admin with no error to
     * explain it.
     */
    public Set<String> rolesOf(AccountEntity account) {
        return RoleParser.parse(account.getRoles());
    }

    /** Runs {@code action} once this transaction commits — never if it rolls back. */
    private void afterCommit(Runnable action) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }

    private void appendStateEvent(AccountEntity account, String eventType, String reason) {
        var payload = new AccountEvents.AccountStateChanged(
                account.getAccountId().toString(),
                account.getDisplayName(),
                account.getState(),
                account.getAggregateVersion(),
                reason);

        outboxWriter.append(new EventEnvelope<>(
                UUID.randomUUID(),
                eventType,
                1,
                AggregateTypes.ACCOUNT,
                account.getAccountId().toString(),
                account.getAggregateVersion(),
                Instant.now(),
                PRODUCER,
                MODULE,
                MDC.get("correlationId"),
                null,
                payload));
    }

    private void appendProfileEvent(AccountEntity account) {
        var payload = new AccountEvents.AccountProfileChanged(
                account.getAccountId().toString(),
                account.getDisplayName(),
                account.getHandle(),
                account.getAggregateVersion());

        outboxWriter.append(new EventEnvelope<>(
                UUID.randomUUID(),
                EventTypes.ACCOUNT_PROFILE_CHANGED,
                1,
                AggregateTypes.ACCOUNT,
                account.getAccountId().toString(),
                account.getAggregateVersion(),
                Instant.now(),
                PRODUCER,
                MODULE,
                MDC.get("correlationId"),
                null,
                payload));
    }

    private static AccountView toView(AccountEntity account) {
        return new AccountView(
                account.getAccountId().toString(),
                account.getDisplayName(),
                account.getHandle(),
                account.getBio(),
                account.getState(),
                account.getAggregateVersion(),
                account.getCreatedAt());
    }

    private static UUID parseId(String accountId) {
        return UUID.fromString(accountId);
    }
}
