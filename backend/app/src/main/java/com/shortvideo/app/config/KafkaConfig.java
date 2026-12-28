package com.shortvideo.app.config;

import com.shortvideo.video.domain.VideoExceptions;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientConnectionException;
import java.util.Map;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.hibernate.exception.JDBCConnectionException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;

/**
 * Explicitly idempotent producer for the outbox relay (brief section 11).
 *
 * <p>Required: enable.idempotence=true, acks=all, retries>0,
 * max.in.flight<=5, delivery.timeout >= request.timeout + linger.
 * retries=MAX_VALUE is not infinite retry — delivery.timeout.ms is the real
 * deadline, after which the relay does an ownership-checked outbox retry.
 *
 * <p>The factory is built by hand, which switches off Spring Boot's auto-configured one, so
 * connection and security settings ({@code security.protocol}, {@code sasl.*}, {@code ssl.*})
 * are taken from {@link KafkaProperties} here. Without that, enabling SASL_SSL in the
 * environment would secure the consumers but leave this producer talking plaintext.
 */
@Configuration
public class KafkaConfig {

    @Bean
    public ProducerFactory<String, String> producerFactory(
            KafkaProperties kafkaProperties, ObjectProvider<SslBundles> sslBundles) {
        Map<String, Object> props = kafkaProperties.buildProducerProperties(sslBundles.getIfAvailable());
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.RETRIES_CONFIG, Integer.MAX_VALUE);
        props.put(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION, 5);
        props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 30_000);
        props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 10_000);
        // The relay now puts a whole round of events in flight at once, so batching pays off:
        // linger gives the producer a moment to gather them, and the JSON payloads compress well.
        props.put(ProducerConfig.LINGER_MS_CONFIG, 5);
        props.put(ProducerConfig.BATCH_SIZE_CONFIG, 64 * 1024);
        props.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, "lz4");
        return new DefaultKafkaProducerFactory<>(props);
    }

    @Bean
    public KafkaTemplate<String, String> kafkaTemplate(ProducerFactory<String, String> producerFactory) {
        return new KafkaTemplate<>(producerFactory);
    }

    /**
     * After 5 retries (1s, 2s, 4s, 8s, 16s — ~31s total, well under the 300s
     * {@code max.poll.interval.ms} default) a record still failing is published to
     * {@code <topic>.DLT} instead of being silently skipped — the previous default
     * error handler retried 9 times with no backoff, then committed the offset and
     * moved on, losing the record with no trace.
     *
     * <p>Reuses the app's own idempotent-producer {@code kafkaTemplate} for the DLT
     * publish rather than a separate producer, so the safety properties configured
     * in {@link #producerFactory} apply there too.
     */
    @Bean
    public DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<String, String> kafkaTemplate) {
        // The default destination keeps the source partition number. The DLT topics have one
        // partition while the source topics have three, so a record from partition 1 or 2 was
        // published to a partition that does not exist; that failure is only logged, and the
        // listener then moved past the record, losing it. A negative partition leaves the choice
        // to the producer.
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(
                kafkaTemplate, (record, exception) -> new TopicPartition(record.topic() + ".DLT", -1));
        ExponentialBackOffWithMaxRetries backoff = new ExponentialBackOffWithMaxRetries(5);
        backoff.setInitialInterval(1_000L);
        backoff.setMultiplier(2.0);
        backoff.setMaxInterval(30_000L);

        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, backoff);
        // A MinIO or database that cannot be reached is not a bad record: the event is good and
        // the dependency will be back. The default ~31 seconds is shorter than a restart or a blip
        // of any size, and a record that lands in the DLT then has to be replayed by hand. Give
        // those a longer run, still inside max.poll.interval.
        handler.setBackOffFunction((record, exception) -> isDependencyOutage(exception) ? storeOutageBackoff() : null);
        // These never succeed on retry (malformed payload, bad envelope shape) — send
        // straight to the DLT instead of burning the retry budget on a fixed outcome.
        handler.addNotRetryableExceptions(
                com.fasterxml.jackson.core.JsonProcessingException.class, IllegalArgumentException.class);
        return handler;
    }

    /** 1, 2, 4, 8, 16, then 30 seconds, nine retries: about 2.5 minutes against the 5-minute poll interval. */
    static ExponentialBackOffWithMaxRetries storeOutageBackoff() {
        ExponentialBackOffWithMaxRetries backoff = new ExponentialBackOffWithMaxRetries(9);
        backoff.setInitialInterval(1_000L);
        backoff.setMultiplier(2.0);
        backoff.setMaxInterval(30_000L);
        return backoff;
    }

    private static boolean isDependencyOutage(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof VideoExceptions.AssetStoreUnavailable
                    || t instanceof DataAccessResourceFailureException
                    || t instanceof JDBCConnectionException
                    || t instanceof SQLTransientConnectionException
                    || t instanceof SQLRecoverableException) {
                return true;
            }
        }
        return false;
    }

    /**
     * Every {@code @KafkaListener} in this app applies its business update inside a
     * transaction that commits before the listener method returns (Rule 5), and offsets
     * are committed only after that, never before.
     *
     * <p>The offset is committed once per poll rather than once per record
     * ({@code BATCH}, not {@code RECORD}): every consumer deduplicates through the
     * durable inbox, so committing less often costs nothing in correctness. If the process
     * dies mid-poll, at most {@code max.poll.records} records are delivered again and the
     * inbox absorbs them. Measured locally, a synchronous offset commit per record cut a
     * listener to about 40% of its throughput.
     *
     * <p>One consumer thread per partition (the topics have three). Retrying a failing record
     * blocks the thread that polled it, for ~31 seconds, or ~2.5 minutes for a store outage; with a
     * single thread that held back every partition of the topic, so one video waiting on a missing
     * draft delayed all the others. Order across partitions was never guaranteed (a publication event can
     * overtake the upload event), and the handlers already cope: version guards, a retry for a missing
     * draft, a retry after an optimistic-lock conflict. A listener can still set its own
     * {@code concurrency}.
     */
    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, String> kafkaListenerContainerFactory(
            ConsumerFactory<String, String> consumerFactory,
            DefaultErrorHandler kafkaErrorHandler,
            @Value("${shortvideo.kafka.listener-concurrency:3}") int concurrency) {
        ConcurrentKafkaListenerContainerFactory<String, String> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(consumerFactory);
        factory.setConcurrency(concurrency);
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.BATCH);
        factory.setCommonErrorHandler(kafkaErrorHandler);
        return factory;
    }
}
