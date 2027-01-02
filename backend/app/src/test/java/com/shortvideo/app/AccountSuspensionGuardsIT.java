package com.shortvideo.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.shortvideo.account.api.AccountState;
import com.shortvideo.account.domain.AccountService;
import com.shortvideo.shared.security.JwtService;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Guards for admin account state changes against real PostgreSQL and Redis:
 * 1) an admin cannot suspend themselves or the last active admin (including under concurrency);
 * 2) suspending an account wins against a concurrent profile write instead of failing with 409;
 * 3) reinstating with a stale blockingVersion is refused with 409 instead of clearing a newer block.
 */
class AccountSuspensionGuardsIT extends AbstractDatabaseIT {

    @Autowired TestRestTemplate rest;
    @Autowired AccountService accountService;
    @Autowired JwtService jwtService;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;

    @LocalServerPort int port;

    private final java.util.List<UUID> createdAccounts = new java.util.ArrayList<>();

    @AfterEach
    void cleanUp() {
        for (UUID id : createdAccounts) {
            jdbc.update("DELETE FROM platform.revocation WHERE subject_type = 'ACCOUNT' AND subject_id = ?", id.toString());
            jdbc.update("DELETE FROM account.account WHERE account_id = ?", id);
        }
        createdAccounts.clear();
    }

    @Test
    void anAdminCannotSuspendThemselves() {
        AccountWithToken admin = createAccount("USER,ADMIN");
        // Ensure a second admin exists so the refusal is specifically self-suspend.
        createAccount("USER,ADMIN");

        ResponseEntity<Map> response = post(
                "/internal/v1/accounts/" + admin.id() + "/suspend",
                admin.token(),
                Map.of("reason", "oops"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(stateOf(admin.id())).isEqualTo(AccountState.ACTIVE);
    }

    @Test
    void cannotSuspendTheLastActiveAdmin() {
        // Temporarily deactivate any active admins left by other tests sharing this DB.
        List<UUID> otherActiveAdmins = jdbc.queryForList(
                """
                SELECT account_id FROM account.account
                WHERE state = 'ACTIVE'
                  AND upper(roles) ~ '(^|,)[[:space:]]*ADMIN[[:space:]]*(,|$)'
                """,
                UUID.class);
        for (UUID id : otherActiveAdmins) {
            jdbc.update("UPDATE account.account SET state = 'SUSPENDED' WHERE account_id = ?", id);
        }
        try {
            // Free-text roles with lowercase and whitespace must still count as ADMIN, while
            // role names that merely contain ADMIN as a substring must not count as a backup admin.
            AccountWithToken lastAdmin = createAccount("user, admin ");
            createAccount("USER,SUPER_ADMIN,ADMIN_VIEWER");
            String externalActorId = UUID.randomUUID().toString();

            ResponseEntity<Map> response = post(
                    "/internal/v1/accounts/" + lastAdmin.id() + "/suspend",
                    jwtService.issue(externalActorId, Set.of("ADMIN")).token(),
                    Map.of("reason", "lockout"));
            // Note: externalActorId is not a real row; verify via service directly so the
            // filter's live-role check does not turn this into a 401/403 before reaching the guard.
            assertThat(stateOf(lastAdmin.id())).isEqualTo(AccountState.ACTIVE);

            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                            accountService.changeState(lastAdmin.id().toString(), AccountState.SUSPENDED, "lockout", externalActorId))
                    .isInstanceOf(com.shortvideo.account.domain.AccountExceptions.CannotSuspendLastAdmin.class);
            assertThat(stateOf(lastAdmin.id())).isEqualTo(AccountState.ACTIVE);
        } finally {
            for (UUID id : otherActiveAdmins) {
                jdbc.update("UPDATE account.account SET state = 'ACTIVE' WHERE account_id = ?", id);
            }
        }
    }

    @Test
    void twoAdminsSuspendingEachOtherConcurrentlyLeaveOneActiveAdmin() throws Exception {
        List<UUID> otherActiveAdmins = jdbc.queryForList(
                """
                SELECT account_id FROM account.account
                WHERE state = 'ACTIVE'
                  AND upper(roles) ~ '(^|,)[[:space:]]*ADMIN[[:space:]]*(,|$)'
                """,
                UUID.class);
        for (UUID id : otherActiveAdmins) {
            jdbc.update("UPDATE account.account SET state = 'SUSPENDED' WHERE account_id = ?", id);
        }
        try {
            AccountWithToken adminA = createAccount("USER,ADMIN");
            AccountWithToken adminB = createAccount("USER,ADMIN");

            CountDownLatch start = new CountDownLatch(1);
            AtomicInteger succeeded = new AtomicInteger();
            AtomicInteger failed = new AtomicInteger();

            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                Future<?> f1 = pool.submit(() -> {
                    await(start);
                    try {
                        accountService.changeState(adminB.id().toString(), AccountState.SUSPENDED, "by A", adminA.id().toString());
                        succeeded.incrementAndGet();
                    } catch (RuntimeException e) {
                        failed.incrementAndGet();
                    }
                });
                Future<?> f2 = pool.submit(() -> {
                    await(start);
                    try {
                        accountService.changeState(adminA.id().toString(), AccountState.SUSPENDED, "by B", adminB.id().toString());
                        succeeded.incrementAndGet();
                    } catch (RuntimeException e) {
                        failed.incrementAndGet();
                    }
                });
                start.countDown();
                f1.get(10, TimeUnit.SECONDS);
                f2.get(10, TimeUnit.SECONDS);
            }

            assertThat(succeeded.get()).isEqualTo(1);
            assertThat(failed.get()).isEqualTo(1);
            long activeCount = List.of(stateOf(adminA.id()), stateOf(adminB.id())).stream()
                    .filter(s -> s == AccountState.ACTIVE)
                    .count();
            assertThat(activeCount).isEqualTo(1);
        } finally {
            for (UUID id : otherActiveAdmins) {
                jdbc.update("UPDATE account.account SET state = 'ACTIVE' WHERE account_id = ?", id);
            }
        }
    }

    @Test
    void activeAdminCheckUsesPartialIndexAndDoesNotWaitOnUnrelatedAdminRowLock() throws Exception {
        AccountWithToken actorAdmin = createAccount("USER,ADMIN");
        AccountWithToken targetAdmin = createAccount("USER,ADMIN");
        AccountWithToken unrelatedAdmin = createAccount("USER,ADMIN");

        List<String> plan = transactions.execute(status -> {
            jdbc.execute("SET LOCAL enable_seqscan = off");
            return jdbc.queryForList(
                    """
                    EXPLAIN (COSTS OFF)
                    SELECT 1 FROM account.account
                    WHERE state = 'ACTIVE'
                      AND upper(roles) ~ '(^|,)[[:space:]]*ADMIN[[:space:]]*(,|$)'
                      AND account_id <> ?
                    LIMIT 1
                    """,
                    String.class,
                    targetAdmin.id());
        });
        assertThat(String.join("\n", plan))
                .contains("account_active_admin_idx")
                .doesNotContain("Seq Scan");

        CountDownLatch unrelatedRowLocked = new CountDownLatch(1);
        CountDownLatch suspensionFinished = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newFixedThreadPool(1)) {
            Future<?> holder = pool.submit(() -> transactions.executeWithoutResult(status -> {
                jdbc.queryForObject(
                        "SELECT account_id FROM account.account WHERE account_id = ? FOR UPDATE",
                        UUID.class,
                        unrelatedAdmin.id());
                unrelatedRowLocked.countDown();
                await(suspensionFinished);
            }));

            await(unrelatedRowLocked);
            try {
                accountService.changeState(
                        targetAdmin.id().toString(), AccountState.SUSPENDED, "policy", actorAdmin.id().toString());
            } finally {
                suspensionFinished.countDown();
            }
            holder.get(5, TimeUnit.SECONDS);
        }

        assertThat(stateOf(targetAdmin.id())).isEqualTo(AccountState.SUSPENDED);
    }

    @Test
    void suspendWinsOverAConcurrentAccountWriteInsteadOfFailingWith409() throws Exception {
        AccountWithToken admin = createAccount("USER,ADMIN");
        AccountWithToken target = createAccount("USER");

        CountDownLatch writerLockedRow = new CountDownLatch(1);
        CountDownLatch suspendStarted = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> writer = pool.submit(() -> transactions.executeWithoutResult(status -> {
                // Simulate a concurrent profile/password write that commits while suspend is in flight.
                jdbc.update(
                        "UPDATE account.account SET display_name = 'Renamed', aggregate_version = aggregate_version + 1 WHERE account_id = ?",
                        target.id());
                writerLockedRow.countDown();
                await(suspendStarted);
                sleepMillis(150);
            }));

            assertThat(writerLockedRow.await(5, TimeUnit.SECONDS)).isTrue();
            Future<ResponseEntity<Map>> suspend = pool.submit(() -> {
                suspendStarted.countDown();
                return post(
                        "/internal/v1/accounts/" + target.id() + "/suspend",
                        admin.token(),
                        Map.of("reason", "spam"));
            });

            writer.get(10, TimeUnit.SECONDS);
            ResponseEntity<Map> suspendResponse = suspend.get(10, TimeUnit.SECONDS);

            assertThat(suspendResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(stateOf(target.id())).isEqualTo(AccountState.SUSPENDED);
        }
    }

    @Test
    void aStaleReinstateWithAnOlderBlockingVersionIsRefusedAndKeepsTheNewerSuspension() {
        AccountWithToken admin = createAccount("USER,ADMIN");
        AccountWithToken target = createAccount("USER");

        assertThat(post(
                        "/internal/v1/accounts/" + target.id() + "/suspend",
                        admin.token(),
                        Map.of("reason", "first"))
                .getStatusCode())
                .isEqualTo(HttpStatus.OK);
        long firstBlockingVersion = blockingVersionOf(target.id());

        // Another admin reinstates and then suspends again for a new violation.
        accountService.changeState(target.id().toString(), AccountState.ACTIVE, "cleared", admin.id().toString());
        accountService.changeState(target.id().toString(), AccountState.SUSPENDED, "second", admin.id().toString());
        long secondBlockingVersion = blockingVersionOf(target.id());
        assertThat(secondBlockingVersion).isGreaterThan(firstBlockingVersion);

        // Stale admin tab submits reinstate with the first blockingVersion it saw.
        ResponseEntity<Map> staleReinstate = post(
                "/internal/v1/accounts/" + target.id() + "/reinstate",
                admin.token(),
                Map.of("reason", "stale tab", "blockingVersion", firstBlockingVersion));

        assertThat(staleReinstate.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(stateOf(target.id())).isEqualTo(AccountState.SUSPENDED);
        assertThat(revocationActive(target.id())).isTrue();
        assertThat(blockingVersionOf(target.id())).isEqualTo(secondBlockingVersion);

        // Missing blockingVersion is rejected up front as 400.
        ResponseEntity<Map> missingVersion = post(
                "/internal/v1/accounts/" + target.id() + "/reinstate",
                admin.token(),
                Map.of("reason", "no version"));
        assertThat(missingVersion.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(stateOf(target.id())).isEqualTo(AccountState.SUSPENDED);

        // Admin search surfaces the current blockingVersion; sending it succeeds.
        String email = jdbc.queryForObject(
                "SELECT email FROM account.account WHERE account_id = ?", String.class, target.id());
        ResponseEntity<Map> search = get("/internal/v1/accounts?q=" + email, admin.token());
        assertThat(search.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) search.getBody().get("items");
        assertThat(items).hasSize(1);
        assertThat(((Number) items.get(0).get("blockingVersion")).longValue()).isEqualTo(secondBlockingVersion);

        ResponseEntity<Map> freshReinstate = post(
                "/internal/v1/accounts/" + target.id() + "/reinstate",
                admin.token(),
                Map.of("reason", "reviewed", "blockingVersion", secondBlockingVersion));
        assertThat(freshReinstate.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(stateOf(target.id())).isEqualTo(AccountState.ACTIVE);
        assertThat(revocationActive(target.id())).isFalse();
    }

    private AccountWithToken createAccount(String roles) {
        UUID id = UUID.randomUUID();
        String suffix = id.toString().replace("-", "").substring(0, 12);
        String handle = "u_" + suffix;
        jdbc.update(
                """
                INSERT INTO account.account (
                    account_id, email, handle, handle_lower, password_hash, password_changed_at,
                    display_name, bio, state, roles, aggregate_version, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'hash', now(), 'Test', '', 'ACTIVE', ?, 0, now(), now())
                """,
                id,
                suffix + "@example.com",
                handle,
                handle,
                roles);
        createdAccounts.add(id);
        return new AccountWithToken(id, jwtService.issue(id.toString(), Set.of("USER", "ADMIN")).token());
    }

    private AccountState stateOf(UUID id) {
        return AccountState.valueOf(jdbc.queryForObject(
                "SELECT state FROM account.account WHERE account_id = ?", String.class, id));
    }

    private long blockingVersionOf(UUID id) {
        return jdbc.queryForObject(
                "SELECT blocking_version FROM platform.revocation WHERE subject_type = 'ACCOUNT' AND subject_id = ? AND source_type = 'ACCOUNT'",
                Long.class,
                id.toString());
    }

    private boolean revocationActive(UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT active FROM platform.revocation WHERE subject_type = 'ACCOUNT' AND subject_id = ? AND source_type = 'ACCOUNT'",
                Boolean.class,
                id.toString()));
    }

    private ResponseEntity<Map> get(String path, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return rest.exchange(url(path), HttpMethod.GET, new HttpEntity<>(headers), Map.class);
    }

    private ResponseEntity<Map> post(String path, String token, Map<String, Object> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange(url(path), HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static void sleepMillis(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private record AccountWithToken(UUID id, String token) {}
}
