package com.shortvideo.search.domain;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shortvideo.account.api.AccountDirectory;
import com.shortvideo.account.api.AccountState;
import com.shortvideo.account.api.AccountView;
import com.shortvideo.shared.events.AggregateTypes;
import com.shortvideo.shared.events.EventEnvelope;
import com.shortvideo.shared.events.EventTypes;
import com.shortvideo.shared.inbox.InboxGuard;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class AccountSearchListenerTest {

    private final InboxGuard inbox = mock(InboxGuard.class);
    private final SearchIndexService index = mock(SearchIndexService.class);
    private final AccountDirectory accounts = mock(AccountDirectory.class);
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
            .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private final AccountSearchListener listener = new AccountSearchListener(
            inbox, index, accounts, mapper, new TransactionTemplate(mock(PlatformTransactionManager.class)));

    private String event(String eventType) throws Exception {
        var envelope = new EventEnvelope<>(
                UUID.randomUUID(), eventType, 1, AggregateTypes.ACCOUNT, "a1",
                4L, Instant.now(), "account", "account", "corr", null, Map.of("accountId", "a1"));
        return mapper.writeValueAsString(envelope);
    }

    private void accountIs(String name, String handle) {
        when(accounts.find("a1")).thenReturn(Optional.of(
                new AccountView("a1", name, handle, null, AccountState.ACTIVE, 5L, Instant.now())));
    }

    @Test
    void aProfileChangeRewritesTheCreatorFromCurrentAccountStateThenClaims() throws Exception {
        accountIs("Dat Vo", "datvo");

        listener.onAccountEvent(event(EventTypes.ACCOUNT_PROFILE_CHANGED));

        InOrder order = inOrder(index, inbox);
        order.verify(index).updateCreator("a1", "Dat Vo", "datvo");
        order.verify(inbox).claim(any(), any());
    }

    @Test
    void otherAccountEventsAreIgnoredWithoutOpeningATransaction() throws Exception {
        listener.onAccountEvent(event(EventTypes.ACCOUNT_SUSPENDED));

        verify(index, never()).updateCreator(any(), any(), any());
        verify(inbox, never()).claim(any(), any());
    }

    @Test
    void aFailedRewriteIsNotClaimedSoItComesBack() throws Exception {
        accountIs("Dat Vo", "datvo");
        doThrow(new SearchUnavailableException("down", null)).when(index).updateCreator(any(), any(), any());

        assertThatThrownBy(() -> listener.onAccountEvent(event(EventTypes.ACCOUNT_PROFILE_CHANGED)))
                .isInstanceOf(RuntimeException.class);

        verify(inbox, never()).claim(any(), any());
    }
}
