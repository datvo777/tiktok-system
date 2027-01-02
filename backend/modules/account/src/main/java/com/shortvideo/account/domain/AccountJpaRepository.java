package com.shortvideo.account.domain;

import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Package-private by convention: only the account module uses it. */
interface AccountJpaRepository extends JpaRepository<AccountEntity, UUID> {

    Optional<AccountEntity> findByEmail(String email);

    boolean existsByEmail(String email);

    Optional<AccountEntity> findByHandleLower(String handleLower);

    boolean existsByHandleLower(String handleLower);

    /** Batch form of {@link #findByHandleLower}, for resolving several @mentions in one comment. */
    List<AccountEntity> findAllByHandleLowerIn(Collection<String> handleLowers);

    /** Admin search (brief section 18-adjacent admin surface): partial, case-insensitive email match. */
    List<AccountEntity> findByEmailContainingIgnoreCaseOrderByCreatedAtDesc(String emailFragment, Pageable pageable);

    /** First page of a keyset-paginated full scan, for {@link AccountService#allAccountIds}. */
    List<AccountEntity> findAllByOrderByAccountIdAsc(Pageable pageable);

    /** Next page of that same scan, continuing after the previous page's last id. */
    List<AccountEntity> findByAccountIdGreaterThanOrderByAccountIdAsc(UUID accountId, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM AccountEntity a WHERE a.accountId = :accountId")
    Optional<AccountEntity> findByIdForUpdate(@Param("accountId") UUID accountId);

    /**
     * Serialises transitions that remove active {@code ADMIN} status without row-locking unrelated
     * admins. Must execute as its own statement <em>before</em> {@link #existsAnotherActiveAdmin}
     * under {@code READ COMMITTED} so the existence check takes a fresh post-lock snapshot.
     */
    @Query(
            value = "SELECT true FROM pg_advisory_xact_lock(hashtext('account'), hashtext('active_admin_guard'))",
            nativeQuery = true)
    boolean acquireActiveAdminGuardLock();

    /**
     * Non-locking MVCC check backed by {@code account_active_admin_idx} (V67). Role token matching
     * agrees with {@link com.shortvideo.shared.security.RoleParser}.
     */
    @Query(
            value = """
            SELECT EXISTS (
                SELECT 1 FROM account.account
                WHERE state = 'ACTIVE'
                  AND upper(roles) ~ '(^|,)[[:space:]]*ADMIN[[:space:]]*(,|$)'
                  AND account_id <> :excludedAccountId
            )
            """,
            nativeQuery = true)
    boolean existsAnotherActiveAdmin(@Param("excludedAccountId") UUID excludedAccountId);
}
