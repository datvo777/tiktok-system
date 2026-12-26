package com.shortvideo.social.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.shortvideo.account.api.AccountDirectory;
import com.shortvideo.eligibility.api.EligibilityDirectory;
import com.shortvideo.shared.outbox.OutboxWriter;
import com.shortvideo.shared.revocation.DurableRevocationReader;
import com.shortvideo.shared.security.IpRateLimiter;
import java.util.Set;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SocialWriteRateLimiterTest {

    private static final Duration WINDOW = Duration.ofMinutes(10);

    private final IpRateLimiter counter = mock(IpRateLimiter.class);

    private SocialWriteRateLimiter limiter(boolean enabled) {
        return new SocialWriteRateLimiter(counter, enabled, 1, 2, 3, 4, WINDOW);
    }

    @ParameterizedTest
    @CsvSource({"LIKE,like,1", "FOLLOW,follow,2", "SHARE,share,3", "VIEW,view,4"})
    void eachActionHasItsOwnCounterAndLimit(SocialWriteRateLimiter.Action action, String name, long max) {
        String key = "social:" + name + ":account:a";
        when(counter.increment(key, WINDOW)).thenReturn(max, max + 1);

        assertThatCode(() -> limiter(true).checkAllowed(action, "a")).doesNotThrowAnyException();
        assertThatThrownBy(() -> limiter(true).checkAllowed(action, "a"))
                .isInstanceOfSatisfying(SocialExceptions.WriteRateLimited.class, e ->
                        assertThat(e.retryAfter()).isEqualTo(WINDOW));
    }

    @Test
    void aDisabledLimiterDoesNotCount() {
        assertThatCode(() -> limiter(false).checkAllowed(SocialWriteRateLimiter.Action.LIKE, "a"))
                .doesNotThrowAnyException();

        verify(counter, never()).increment(any(), any());
    }

    @Test
    void aThrottledLikeFollowShareOrViewNeverReachesTheDatabaseOrTheOutbox() {
        var repository = mock(SocialRepository.class);
        var eligibility = mock(EligibilityDirectory.class);
        var accounts = mock(AccountDirectory.class);
        var outbox = mock(OutboxWriter.class);
        var rateLimiter = mock(SocialWriteRateLimiter.class);
        var service = new SocialService(
                repository, eligibility, accounts, outbox, mock(CommentRateLimiter.class), rateLimiter, mock(DurableRevocationReader.class), TransactionOperations.withoutTransaction(), mock(com.shortvideo.shared.audit.AdminActionRecorder.class), new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        String account = UUID.randomUUID().toString();
        String target = UUID.randomUUID().toString();
        doThrow(new SocialExceptions.WriteRateLimited(WINDOW)).when(rateLimiter).checkAllowed(any(), any());

        assertThatThrownBy(() -> service.like(target, account))
                .isInstanceOf(SocialExceptions.WriteRateLimited.class);
        assertThatThrownBy(() -> service.follow(account, target))
                .isInstanceOf(SocialExceptions.WriteRateLimited.class);
        assertThatThrownBy(() -> service.share(target, account))
                .isInstanceOf(SocialExceptions.WriteRateLimited.class);
        assertThatThrownBy(() -> service.recordView(target, account, 3_000, false))
                .isInstanceOf(SocialExceptions.WriteRateLimited.class);

        verifyNoInteractions(repository, eligibility, accounts, outbox);
    }

    /** The limit is a Redis call; none of these may hold a database connection while it waits. */
    @Test
    void noRateLimitedWriteOpensItsTransactionBeforeTheLimitIsChecked() {
        var limited = Set.of("like", "follow", "share", "recordView", "comment", "reply");

        assertThat(SocialService.class.getDeclaredMethods())
                .filteredOn(m -> Modifier.isPublic(m.getModifiers()) && limited.contains(m.getName()))
                .hasSizeGreaterThanOrEqualTo(limited.size())
                .noneMatch(m -> m.isAnnotationPresent(Transactional.class));
    }

    @Test
    void takingBackALikeOrAFollowIsNeverThrottled() {
        var rateLimiter = mock(SocialWriteRateLimiter.class);
        var eligibility = mock(EligibilityDirectory.class);
        var service = new SocialService(
                mock(SocialRepository.class), eligibility, mock(AccountDirectory.class), mock(OutboxWriter.class),
                mock(CommentRateLimiter.class), rateLimiter, mock(DurableRevocationReader.class), TransactionOperations.withoutTransaction(), mock(com.shortvideo.shared.audit.AdminActionRecorder.class), new io.micrometer.core.instrument.simple.SimpleMeterRegistry());

        service.unlike(UUID.randomUUID().toString(), UUID.randomUUID().toString());
        service.unfollow(UUID.randomUUID().toString(), UUID.randomUUID().toString());

        verifyNoInteractions(rateLimiter);
    }
}
