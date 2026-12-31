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

    /** Scalar lookup so lock-ordering decisions do not cache a stale entity in the persistence context. */
    @Query("SELECT a.roles FROM AccountEntity a WHERE a.accountId = :accountId")
    Optional<String> findRolesByAccountId(@Param("accountId") UUID accountId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM AccountEntity a WHERE a.accountId = :accountId")
    Optional<AccountEntity> findByIdForUpdate(@Param("accountId") UUID accountId);

    /**
     * Locks every active admin row in deterministic {@code account_id} order so concurrent
     * admin suspensions cannot deadlock and cannot both observe another active admin.
     * Role token normalisation matches {@link com.shortvideo.shared.security.RoleParser}.
     */
    @Query(value = """
            SELECT account_id FROM account.account
            WHERE state = 'ACTIVE'
              AND 'ADMIN' = ANY(ARRAY(SELECT upper(trim(r)) FROM unnest(string_to_array(roles, ',')) AS r))
            ORDER BY account_id
            FOR UPDATE
            """, nativeQuery = true)
    List<UUID> lockActiveAdminIds();
}
