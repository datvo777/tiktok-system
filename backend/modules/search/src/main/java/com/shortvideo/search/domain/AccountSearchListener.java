package com.shortvideo.search.domain;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shortvideo.account.api.AccountDirectory;
import com.shortvideo.shared.events.EnvelopeCodec;
import com.shortvideo.shared.events.EventEnvelope;
import com.shortvideo.shared.events.EventTypes;
import com.shortvideo.shared.events.Topics;
import com.shortvideo.shared.inbox.InboxGuard;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Keeps the creator name and handle on indexed videos current. They are copied into each
 * document at publish time, so a rename or handle change would otherwise leave a creator's
 * existing videos under the old name and unfindable by the new handle.
 *
 * <p>The index is rewritten from the account's <em>current</em> state, read through
 * {@link AccountDirectory}, not from the event's payload: a redelivered older event then
 * cannot put an old name back.
 */
@Component
class AccountSearchListener {

    private static final String CONSUMER = "search-account-indexer";
    private static final Logger log = LoggerFactory.getLogger(AccountSearchListener.class);

    private final InboxGuard inbox;
    private final SearchIndexService indexService;
    private final AccountDirectory accountDirectory;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transaction;

    AccountSearchListener(
            InboxGuard inbox,
            SearchIndexService indexService,
            AccountDirectory accountDirectory,
            ObjectMapper objectMapper,
            TransactionTemplate transaction) {
        this.inbox = inbox;
        this.indexService = indexService;
        this.accountDirectory = accountDirectory;
        this.objectMapper = objectMapper;
        this.transaction = transaction;
    }

    /**
     * Not {@code @Transactional}, for the reason {@link VideoSearchListener#onVideoEvent} gives:
     * the rewrite is a call to OpenSearch and must not hold a database connection while it
     * answers. The rewrite is idempotent, so doing it before the claim is safe; one that throws
     * is not claimed and is redelivered. The topic carries other account events, which are
     * ignored without opening a transaction.
     */
    @KafkaListener(topics = Topics.ACCOUNT_EVENTS, groupId = CONSUMER)
    public void onAccountEvent(String payload) {
        try {
            EventEnvelope<Map<String, Object>> envelope = EnvelopeCodec.decode(objectMapper, payload);
            if (!EventTypes.ACCOUNT_PROFILE_CHANGED.equals(envelope.eventType())) {
                return;
            }
            accountDirectory.find(envelope.aggregateId()).ifPresent(account ->
                    indexService.updateCreator(account.accountId(), account.displayName(), account.handle()));
            transaction.executeWithoutResult(status -> inbox.claim(CONSUMER, envelope.eventId()));
        } catch (Exception e) {
            log.warn("Failed to apply account event to the search index; will retry on redelivery", e);
            throw new RuntimeException(e);
        }
    }
}
