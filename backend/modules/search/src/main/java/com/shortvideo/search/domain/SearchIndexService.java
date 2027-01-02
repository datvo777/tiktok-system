package com.shortvideo.search.domain;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Talks to OpenSearch's REST API directly (brief section 19, Milestone 7).
 * Every write uses {@code version_type=external} keyed on the publication
 * aggregate's own version: OpenSearch itself rejects a write whose version is
 * not strictly greater than what is stored, which is exactly the acceptance
 * criterion "older index versions cannot overwrite newer documents" -- no
 * extra guard logic needed here beyond passing the version through.
 *
 * <p>A search-side outage or a version conflict never throws back into an
 * upload or playback code path: nothing on those paths calls this class.
 * Indexing runs only from an independent Kafka consumer, so a slow or down
 * OpenSearch delays index freshness, never upload or playback (Milestone 7
 * acceptance criterion).
 */
@Component
public class SearchIndexService {

    private static final Logger log = LoggerFactory.getLogger(SearchIndexService.class);
    private static final String INDEX = "videos";
    private static final String INDEX_TEMPLATE = "videos-template";
    /** OpenSearch's default {@code index.max_result_window}: a query reaching past it is refused. */
    private static final int MAX_RESULT_WINDOW = 10_000;
    private static final Duration ENSURE_RETRY_INTERVAL = Duration.ofSeconds(30);
    /** Documents rewritten per round trip when a creator's name or handle changes. */
    private static final int CREATOR_REWRITE_PAGE = 200;
    private static final MediaType NDJSON = MediaType.parseMediaType("application/x-ndjson");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final RestClient client;
    private final int replicas;
    private final LongSupplier nanoTime;
    /** Set once the index is known to exist, so the lazy retry stops probing. */
    private volatile boolean indexReady;
    /** When the index was last prepared, successfully or not; null before the first attempt. */
    private volatile Long lastEnsureAttempt;

    /**
     * @param replicas copies of each shard. A single-node cluster has nowhere to put a replica,
     *     so the index would sit at yellow health for good; local setups pass 0. Applies when
     *     the index is created, not to one that already exists.
     */
    @Autowired
    public SearchIndexService(
            RestClient openSearchClient, @Value("${shortvideo.opensearch.replicas:1}") int replicas) {
        this(openSearchClient, replicas, System::nanoTime);
    }

    SearchIndexService(RestClient openSearchClient, LongSupplier nanoTime) {
        this(openSearchClient, 1, nanoTime);
    }

    SearchIndexService(RestClient openSearchClient, int replicas, LongSupplier nanoTime) {
        this.client = openSearchClient;
        this.replicas = replicas;
        this.nanoTime = nanoTime;
    }

    /**
     * An exception thrown from an {@code ApplicationReadyEvent} listener propagates
     * out of {@code SpringApplication.run} and terminates the process. Left
     * unguarded, a slow or absent OpenSearch at boot took upload, playback,
     * moderation and the feed down with it — the exact coupling this class's
     * contract promises does not exist. Failure is logged and retried lazily
     * instead.
     */
    @EventListener(ApplicationReadyEvent.class)
    void ensureIndexOnStartup() {
        if (!tryEnsureIndex()) {
            log.warn(
                    "OpenSearch index '{}' could not be prepared at startup; search will retry on first use. "
                            + "Indexing and search are degraded until then; nothing else is affected.",
                    INDEX);
        }
    }

    /**
     * Makes sure the index exists and was created from {@link #INDEX_TEMPLATE}.
     *
     * <p>The mapping lives in an index template rather than in the create call. A
     * template applies to any creation of a matching index, including the implicit
     * one OpenSearch performs when a document is written to an index that does not
     * exist yet. Without it, that first write would let OpenSearch guess field types
     * (a handle would become analysed text, an id would stop matching a {@code term}
     * query) and a mapping cannot be changed in place afterwards.
     *
     * <p>Installing a template is a create-or-replace, so it is safe to repeat and
     * safe for several instances to run at once. The index is created only after the
     * template is in place; if the template could not be installed, nothing is
     * created, because an index made now would get a guessed mapping.
     *
     * @return true when the index is known to exist.
     */
    private boolean tryEnsureIndex() {
        if (indexReady) {
            return true;
        }
        lastEnsureAttempt = nanoTime.getAsLong();
        // Text is matched twice: as written, and with diacritics folded away, so that "viet"
        // finds "Việt" while an exact spelling still ranks first.
        Map<String, Object> foldedText = Map.of(
                "type", "text",
                "fields", Map.of("folded", Map.of("type", "text", "analyzer", "folded")));
        Map<String, Object> template = Map.of(
                "index_patterns", List.of(INDEX),
                "template", Map.of(
                        "settings", Map.of(
                                "number_of_replicas", replicas,
                                "analysis", Map.of("analyzer", Map.of("folded", Map.of(
                                        "type", "custom",
                                        "tokenizer", "standard",
                                        "filter", List.of("lowercase", "asciifolding"))))),
                        "mappings", Map.of(
                                "properties", Map.of(
                                        "videoId", Map.of("type", "keyword"),
                                        "creatorId", Map.of("type", "keyword"),
                                        "creatorDisplayName", foldedText,
                                        // keyword, not text: a handle is one indivisible
                                        // token that people type exactly, so it should not
                                        // be split on underscores or stemmed.
                                        "creatorHandle", Map.of("type", "keyword"),
                                        "title", foldedText,
                                        "description", foldedText,
                                        "publishedAt", Map.of("type", "date")))));
        try {
            HttpStatusCode templateStatus = client.put()
                    .uri("/_index_template/{name}", INDEX_TEMPLATE)
                    .body(template)
                    .exchange((request, resp) -> resp.getStatusCode());
            if (!templateStatus.is2xxSuccessful()) {
                log.warn("Unexpected status installing OpenSearch index template '{}': {}", INDEX_TEMPLATE, templateStatus);
                return false;
            }
            HttpStatusCode status = client.put()
                    .uri("/{index}", INDEX)
                    .exchange((request, resp) -> resp.getStatusCode());
            if (status.is2xxSuccessful()) {
                log.info("OpenSearch index '{}' created from template '{}'", INDEX, INDEX_TEMPLATE);
                indexReady = true;
            } else if (status.value() == 400) {
                log.info("OpenSearch index '{}' already exists", INDEX);
                indexReady = true;
            } else {
                log.warn("Unexpected status creating OpenSearch index '{}': {}", INDEX, status);
            }
        } catch (RuntimeException e) {
            log.warn("Could not reach OpenSearch to prepare index '{}': {}", INDEX, e.getMessage());
        }
        return indexReady;
    }

    /** Best-effort, version-guarded upsert. A 409 means a newer version already won -- not an error. */
    public void indexVideo(
            String videoId,
            String creatorId,
            String creatorDisplayName,
            String creatorHandle,
            String title,
            String description,
            String publishedAt,
            long version) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("videoId", videoId);
        doc.put("creatorId", creatorId);
        doc.put("creatorDisplayName", creatorDisplayName);
        doc.put("creatorHandle", creatorHandle == null ? "" : creatorHandle);
        doc.put("title", title == null ? "" : title);
        doc.put("description", description == null ? "" : description);
        doc.put("publishedAt", publishedAt);
        write("PUT", videoId, version, doc);
    }

    /** Best-effort, version-guarded removal. A 404 (already gone) or 409 (stale) is not an error. */
    public void removeVideo(String videoId, long version) {
        write("DELETE", videoId, version, null);
    }

    /**
     * Matches indexed videos by creator display name, title, or description.
     * Never touches upload or playback.
     *
     * <p>{@code query} is a bound value inside a structured {@code multi_match}
     * clause, not concatenated into a query string, so there is no query-DSL
     * injection here.
     *
     * <p>Ordered by relevance, then newest, then video id. Without the last two, hits
     * with equal scores could swap places between two requests, so offset paging would
     * repeat some results and skip others; the video id makes the order total.
     *
     * @param from offset into the result set. Offset paging rather than a cursor
     *     here, deliberately: a relevance score is not a key to seek from, and unlike
     *     a comment thread, a search result set is re-issued from the top whenever
     *     the term changes.
     */
    public List<Map<String, Object>> search(String query, int from, int size) {
        // A leading @ is how people write a handle; it is not part of the token
        // the index holds, so searching "@dat" has to match the same document as
        // "dat".
        String withoutAt = query.startsWith("@") ? query.substring(1) : query;
        // Handles are stored lower-case and the keyword field compares exactly. The text fields
        // lower-case their input anyway, so this changes nothing for them.
        String normalised = withoutAt.toLowerCase(Locale.ROOT);
        return runQuery(
                Map.of(
                        "multi_match", Map.of(
                                "query", normalised,
                                // Handles are boosted: someone typing a username is
                                // looking for that person, not for videos whose
                                // description happens to contain the word.
                                "fields", List.of(
                                        "creatorHandle^6",
                                        "creatorDisplayName^4", "creatorDisplayName.folded^2",
                                        "title^2", "title.folded",
                                        "description^2", "description.folded"))),
                List.of(Map.of("_score", "desc"), Map.of("publishedAt", "desc"), Map.of("videoId", "asc")),
                from,
                size);
    }

    /**
     * A creator's published videos, newest first. The index only ever holds
     * published documents (see {@link VideoSearchListener}), so -- same as
     * {@link #search} -- no separate eligibility check is needed here.
     */
    public List<Map<String, Object>> byCreator(String creatorId, int from, int size) {
        return runQuery(
                Map.of("term", Map.of("creatorId", creatorId)),
                List.of(Map.of("publishedAt", "desc"), Map.of("videoId", "asc")),
                from,
                size);
    }

    /**
     * Brings the creator name and handle stored on each of a creator's documents in line with
     * the account. The index holds both as of publish time, so a rename would otherwise leave
     * the old name (and no way to find the video by the new handle).
     *
     * <p>Each document is rewritten with {@code version_type=external_gte} at the version it
     * was read at, not through {@code _update_by_query}: that one writes with OpenSearch's
     * own versioning and would bump {@code _version} past the publication aggregate's, after
     * which the video's next real event (a removal, say) would be refused as stale. Here the
     * version is unchanged, and a document a newer event has meanwhile replaced answers 409
     * and is left alone -- that write already carried the current name.
     *
     * <p>Throws when the cluster cannot be reached or refuses a rewrite, so the caller's
     * event is redelivered; rewriting a document already up to date is skipped.
     */
    @SuppressWarnings("unchecked")
    public void updateCreator(String creatorId, String displayName, String handle) {
        if (!tryEnsureIndex()) {
            throw new SearchUnavailableException("OpenSearch index '" + INDEX + "' is not ready", null);
        }
        String newHandle = handle == null ? "" : handle;
        List<Object> after = null;
        while (true) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("query", Map.of("term", Map.of("creatorId", creatorId)));
            body.put("sort", List.of(Map.of("videoId", "asc")));
            body.put("version", true);
            body.put("size", CREATOR_REWRITE_PAGE);
            if (after != null) {
                body.put("search_after", after);
            }
            Map<String, Object> response = exchangeJson(() -> client.post()
                    .uri("/{index}/_search", INDEX)
                    .body(body)
                    .retrieve()
                    .body(Map.class));
            if (response == null
                    || !(response.get("hits") instanceof Map<?, ?> outer)
                    || !(outer.get("hits") instanceof List<?> hits)
                    || hits.isEmpty()) {
                return;
            }
            StringBuilder bulk = new StringBuilder();
            for (Object o : hits) {
                if (!(o instanceof Map<?, ?> hit) || !(hit.get("_source") instanceof Map<?, ?> src)) {
                    continue;
                }
                if (displayName.equals(src.get("creatorDisplayName")) && newHandle.equals(src.get("creatorHandle"))) {
                    continue;
                }
                Map<String, Object> doc = new LinkedHashMap<>((Map<String, Object>) src);
                doc.put("creatorDisplayName", displayName);
                doc.put("creatorHandle", newHandle);
                Map<String, Object> action = Map.of("index", Map.of(
                        "_id", hit.get("_id"),
                        "version", hit.get("_version"),
                        "version_type", "external_gte"));
                try {
                    bulk.append(JSON.writeValueAsString(action)).append('\n')
                            .append(JSON.writeValueAsString(doc)).append('\n');
                } catch (JsonProcessingException e) {
                    throw new IllegalStateException("Could not serialise search document", e);
                }
            }
            if (!bulk.isEmpty()) {
                writeBulk(bulk.toString());
            }
            if (hits.size() < CREATOR_REWRITE_PAGE
                    || !(hits.get(hits.size() - 1) instanceof Map<?, ?> last)
                    || !(last.get("sort") instanceof List<?> sort)) {
                return;
            }
            after = (List<Object>) sort;
        }
    }

    @SuppressWarnings("unchecked")
    private void writeBulk(String ndjson) {
        Map<String, Object> result = exchangeJson(() -> client.post()
                .uri("/{index}/_bulk", INDEX)
                .contentType(NDJSON)
                .body(ndjson)
                .retrieve()
                .body(Map.class));
        if (result == null || !Boolean.TRUE.equals(result.get("errors"))) {
            return;
        }
        // 409 is a newer version having won, which is the outcome we want. Anything else is
        // a failure to rewrite, and the event has to come back round.
        if (result.get("items") instanceof List<?> items) {
            for (Object item : items) {
                if (item instanceof Map<?, ?> m && m.get("index") instanceof Map<?, ?> r
                        && r.get("status") instanceof Number status
                        && status.intValue() >= 300
                        && status.intValue() != 409) {
                    throw new SearchUnavailableException(
                            "OpenSearch refused to rewrite " + r.get("_id") + " (status " + status + ")", null);
                }
            }
        }
    }

    /** Maps a transport failure to {@link SearchUnavailableException}; other errors surface as they are. */
    private <T> T exchangeJson(java.util.function.Supplier<T> call) {
        try {
            return call.get();
        } catch (ResourceAccessException | HttpServerErrorException | HttpClientErrorException.TooManyRequests e) {
            throw unavailable(e);
        } catch (RestClientException e) {
            if (e.getCause() instanceof IOException) {
                throw unavailable(e);
            }
            throw e;
        }
    }

    /**
     * A search-side outage answers 503 rather than 500: it is a dependency being
     * unavailable, not this service failing, and the distinction is what tells a
     * client to retry. A query OpenSearch refuses as wrong is not an outage and is
     * left to surface as a 500, since sending it again cannot succeed. The response
     * shape is also navigated defensively — an unexpected body should produce no
     * results, not a {@code NullPointerException} rendered as an internal error.
     *
     * <p>Nothing past {@link #MAX_RESULT_WINDOW} is asked for: a page reaching over
     * it is cut short, and one starting beyond it is empty.
     */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> runQuery(Map<String, Object> query, List<?> sort, int from, int size) {
        if (from >= MAX_RESULT_WINDOW) {
            return List.of();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", query);
        if (sort != null) {
            body.put("sort", sort);
        }
        body.put("from", from);
        body.put("size", Math.min(size, MAX_RESULT_WINDOW - from));

        // Not on every search while it keeps failing: each attempt can wait out a timeout of
        // its own before the query waits out another.
        if (ensureRetryDue()) {
            tryEnsureIndex();
        }
        Map<String, Object> response;
        try {
            response = client.post()
                    .uri("/{index}/_search", INDEX)
                    .body(body)
                    .retrieve()
                    .body(Map.class);
        } catch (HttpClientErrorException.NotFound e) {
            indexReady = false; // the index is gone; prepare it again
            throw unavailable(e);
        } catch (ResourceAccessException | HttpServerErrorException | HttpClientErrorException.TooManyRequests e) {
            throw unavailable(e);
        } catch (RestClientException e) {
            // A connection that drops or times out part-way through the response body.
            if (e.getCause() instanceof IOException) {
                throw unavailable(e);
            }
            throw e;
        }
        if (!(response instanceof Map) || !(response.get("hits") instanceof Map<?, ?> hitsOuter)) {
            return List.of();
        }
        if (!(hitsOuter.get("hits") instanceof List<?> hits)) {
            return List.of();
        }
        return hits.stream()
                .filter(Map.class::isInstance)
                .map(h -> ((Map<String, Object>) h).get("_source"))
                .filter(Map.class::isInstance)
                .map(source -> (Map<String, Object>) source)
                .toList();
    }

    private boolean ensureRetryDue() {
        Long last = lastEnsureAttempt;
        return last == null || nanoTime.getAsLong() - last >= ENSURE_RETRY_INTERVAL.toNanos();
    }

    private static SearchUnavailableException unavailable(RestClientException e) {
        log.warn("OpenSearch query failed: {}", e.getMessage());
        return new SearchUnavailableException("Search is temporarily unavailable", e);
    }

    private void write(String method, String videoId, long version, Map<String, Object> doc) {
        // Writes prepare the index too: if startup could not, and an event arrives before any
        // search does, OpenSearch would create the index implicitly, before the template exists.
        // That includes a removal, since a DELETE with an external version creates a missing
        // index as well. Failing here is redelivered like any other failed write.
        if (!tryEnsureIndex()) {
            throw new SearchUnavailableException("OpenSearch index '" + INDEX + "' is not ready", null);
        }
        try {
            HttpStatusCode status = "DELETE".equals(method)
                    ? client.delete()
                            .uri("/{index}/_doc/{id}?version={v}&version_type=external", INDEX, videoId, version)
                            .exchange((request, resp) -> resp.getStatusCode())
                    : client.put()
                            .uri("/{index}/_doc/{id}?version={v}&version_type=external", INDEX, videoId, version)
                            .body(doc)
                            .exchange((request, resp) -> resp.getStatusCode());
            if (status.is2xxSuccessful()) {
                return;
            }
            if (status.value() == 409 || (status.value() == 404 && "DELETE".equals(method))) {
                log.debug("OpenSearch write for {} was superseded or already absent (status {})", videoId, status.value());
                return;
            }
            log.warn("Unexpected OpenSearch status {} indexing/removing {}", status, videoId);
        } catch (Exception e) {
            // Rule: search outage never blocks upload or playback -- this consumer
            // simply retries on redelivery once OpenSearch recovers (Rule 5's inbox
            // dedup makes a later successful retry safe).
            log.warn("OpenSearch request failed for {}; will retry on redelivery", videoId, e);
            throw e instanceof RuntimeException re ? re : new RuntimeException(e);
        }
    }
}
