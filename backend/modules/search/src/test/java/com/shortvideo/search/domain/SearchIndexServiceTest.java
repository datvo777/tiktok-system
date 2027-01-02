package com.shortvideo.search.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

class SearchIndexServiceTest {

    private static final String BASE = "http://opensearch.test";

    private MockRestServiceServer server;
    private SearchIndexService service;
    private final AtomicLong nanoTime = new AtomicLong();

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl(BASE);
        server = MockRestServiceServer.bindTo(builder).build();
        service = new SearchIndexService(builder.build(), nanoTime::get);
    }

    private void expectTemplateInstalled() {
        server.expect(requestTo(BASE + "/_index_template/videos-template"))
                .andExpect(method(HttpMethod.PUT))
                .andExpect(jsonPath("$.index_patterns[0]").value("videos"))
                .andExpect(jsonPath("$.template.settings.number_of_replicas").value(1))
                .andExpect(jsonPath("$.template.mappings.properties.creatorHandle.type").value("keyword"))
                .andExpect(jsonPath("$.template.mappings.properties.creatorId.type").value("keyword"))
                .andExpect(jsonPath("$.template.settings.analysis.analyzer.folded.filter[1]").value("asciifolding"))
                .andExpect(jsonPath("$.template.mappings.properties.title.fields.folded.analyzer").value("folded"))
                .andExpect(jsonPath("$.template.mappings.properties.publishedAt.type").value("date"))
                .andRespond(withSuccess("{\"acknowledged\":true}", MediaType.APPLICATION_JSON));
    }

    private void expectIndexCreatedEmpty() {
        // The mapping comes from the template, so the create call carries no body.
        server.expect(requestTo(BASE + "/videos"))
                .andExpect(method(HttpMethod.PUT))
                .andExpect(content().string(""))
                .andRespond(withSuccess("{\"acknowledged\":true}", MediaType.APPLICATION_JSON));
    }

    private static final String EMPTY_HITS = "{\"hits\":{\"hits\":[]}}";

    @Test
    void installsTheTemplateBeforeCreatingTheIndex() {
        expectTemplateInstalled();
        expectIndexCreatedEmpty();
        server.expect(requestTo(BASE + "/videos/_search"))
                .andRespond(withSuccess(EMPTY_HITS, MediaType.APPLICATION_JSON));

        assertThat(service.search("dat", 0, 21)).isEmpty();

        server.verify();
    }

    @Test
    void anExistingIndexAnswering400IsTreatedAsReadyAndNotProbedAgain() {
        expectTemplateInstalled();
        server.expect(requestTo(BASE + "/videos")).andRespond(withBadRequest());
        server.expect(requestTo(BASE + "/videos/_search"))
                .andRespond(withSuccess(EMPTY_HITS, MediaType.APPLICATION_JSON));
        // Second search: no template or index call is expected, only the query.
        server.expect(requestTo(BASE + "/videos/_search"))
                .andRespond(withSuccess(EMPTY_HITS, MediaType.APPLICATION_JSON));

        service.search("dat", 0, 21);
        service.search("dat", 0, 21);

        server.verify();
    }

    @Test
    void doesNotCreateTheIndexWhenTheTemplateCouldNotBeInstalled() {
        server.expect(requestTo(BASE + "/_index_template/videos-template")).andRespond(withServerError());
        // No create-index call is expected: an index made now would get a guessed mapping.
        server.expect(requestTo(BASE + "/videos/_search")).andRespond(withServerError());

        assertThatThrownBy(() -> service.search("dat", 0, 21)).isInstanceOf(SearchUnavailableException.class);

        server.verify();
    }

    @Test
    void aWriteIsRefusedWhileTheIndexIsNotReady() {
        server.expect(requestTo(BASE + "/_index_template/videos-template")).andRespond(withServerError());

        assertThatThrownBy(() -> service.indexVideo("v1", "c1", "Dat", "dat", "t", "d", "2026-01-01T00:00:00Z", 1L))
                .isInstanceOf(SearchUnavailableException.class);

        // No document PUT was attempted, so nothing could have created the index implicitly.
        server.verify();
    }

    @Test
    void aRemovalIsRefusedWhileTheIndexIsNotReady() {
        server.expect(requestTo(BASE + "/_index_template/videos-template")).andRespond(withServerError());

        assertThatThrownBy(() -> service.removeVideo("v1", 2L)).isInstanceOf(SearchUnavailableException.class);

        // No DELETE was attempted: with an external version it creates a missing index too.
        server.verify();
    }

    @Test
    void aRemovalGoesThroughOnceTheIndexIsReady() {
        expectTemplateInstalled();
        expectIndexCreatedEmpty();
        server.expect(requestTo(BASE + "/videos/_doc/v1?version=2&version_type=external"))
                .andExpect(method(HttpMethod.DELETE))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        service.removeVideo("v1", 2L);

        server.verify();
    }

    @Test
    void aWriteGoesThroughOnceTheIndexIsReady() {
        expectTemplateInstalled();
        expectIndexCreatedEmpty();
        server.expect(requestTo(BASE + "/videos/_doc/v1?version=1&version_type=external"))
                .andExpect(method(HttpMethod.PUT))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        service.indexVideo("v1", "c1", "Dat", "dat", "t", "d", "2026-01-01T00:00:00Z", 1L);

        server.verify();
    }

    private void expectIndexReady() {
        expectTemplateInstalled();
        expectIndexCreatedEmpty();
    }

    @Test
    void aTypedHandleIsMatchedWhateverItsCaseAndLeadingAt() {
        expectIndexReady();
        server.expect(requestTo(BASE + "/videos/_search"))
                .andExpect(jsonPath("$.query.multi_match.query").value("dat_vo"))
                .andRespond(withSuccess(EMPTY_HITS, MediaType.APPLICATION_JSON));

        service.search("@Dat_Vo", 0, 21);

        server.verify();
    }

    @Test
    void equalScoresAreOrderedNewestFirstThenByIdSoPagesDoNotOverlap() {
        expectIndexReady();
        server.expect(requestTo(BASE + "/videos/_search"))
                .andExpect(jsonPath("$.sort[0]._score").value("desc"))
                .andExpect(jsonPath("$.sort[1].publishedAt").value("desc"))
                .andExpect(jsonPath("$.sort[2].videoId").value("asc"))
                .andRespond(withSuccess(EMPTY_HITS, MediaType.APPLICATION_JSON));

        service.search("dat", 20, 21);

        server.verify();
    }

    @Test
    void theReplicaCountComesFromConfiguration() {
        RestClient.Builder builder = RestClient.builder().baseUrl(BASE);
        server = MockRestServiceServer.bindTo(builder).build();
        service = new SearchIndexService(builder.build(), 0, nanoTime::get);
        server.expect(requestTo(BASE + "/_index_template/videos-template"))
                .andExpect(jsonPath("$.template.settings.number_of_replicas").value(0))
                .andRespond(withSuccess("{\"acknowledged\":true}", MediaType.APPLICATION_JSON));
        expectIndexCreatedEmpty();
        server.expect(requestTo(BASE + "/videos/_search"))
                .andRespond(withSuccess(EMPTY_HITS, MediaType.APPLICATION_JSON));

        service.search("dat", 0, 21);

        server.verify();
    }

    private static String hit(String id, int version, String name, String handle) {
        return "{\"_id\":\"" + id + "\",\"_version\":" + version + ",\"sort\":[\"" + id + "\"],\"_source\":"
                + "{\"videoId\":\"" + id + "\",\"creatorId\":\"c1\",\"creatorDisplayName\":\"" + name
                + "\",\"creatorHandle\":\"" + handle + "\",\"title\":\"t\"}}";
    }

    @Test
    void aRenameRewritesTheCreatorsDocumentsAtTheirOwnVersionAndSkipsUpToDateOnes() {
        expectIndexReady();
        server.expect(requestTo(BASE + "/videos/_search"))
                .andExpect(jsonPath("$.query.term.creatorId").value("c1"))
                .andExpect(jsonPath("$.version").value(true))
                .andExpect(jsonPath("$.sort[0].videoId").value("asc"))
                .andRespond(withSuccess("{\"hits\":{\"hits\":[" + hit("v1", 7, "Old", "old") + ","
                        + hit("v2", 9, "New", "new") + "]}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/videos/_bulk"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Content-Type", "application/x-ndjson"))
                .andExpect(content().string(org.hamcrest.Matchers.allOf(
                        org.hamcrest.Matchers.containsString("\"_id\":\"v1\""),
                        org.hamcrest.Matchers.containsString("\"version\":7"),
                        org.hamcrest.Matchers.containsString("\"version_type\":\"external_gte\""),
                        org.hamcrest.Matchers.containsString("\"creatorDisplayName\":\"New\""),
                        org.hamcrest.Matchers.containsString("\"creatorHandle\":\"new\""),
                        org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("\"_id\":\"v2\"")))))
                .andRespond(withSuccess("{\"errors\":false,\"items\":[]}", MediaType.APPLICATION_JSON));

        service.updateCreator("c1", "New", "new");

        server.verify();
    }

    @Test
    void aRewriteLosingToANewerVersionIsNotAFailureButAnyOtherRefusalIs() {
        expectIndexReady();
        server.expect(requestTo(BASE + "/videos/_search"))
                .andRespond(withSuccess("{\"hits\":{\"hits\":[" + hit("v1", 7, "Old", "old") + "]}}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/videos/_bulk"))
                .andRespond(withSuccess("{\"errors\":true,\"items\":[{\"index\":{\"_id\":\"v1\",\"status\":409}}]}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/videos/_search"))
                .andRespond(withSuccess("{\"hits\":{\"hits\":[" + hit("v1", 7, "Old", "old") + "]}}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/videos/_bulk"))
                .andRespond(withSuccess("{\"errors\":true,\"items\":[{\"index\":{\"_id\":\"v1\",\"status\":503}}]}",
                        MediaType.APPLICATION_JSON));

        service.updateCreator("c1", "New", "new");
        assertThatThrownBy(() -> service.updateCreator("c1", "New", "new"))
                .isInstanceOf(SearchUnavailableException.class);

        server.verify();
    }

    @Test
    void aCreatorWithMoreDocumentsThanOnePageIsRewrittenPageByPage() {
        expectIndexReady();
        StringBuilder full = new StringBuilder("{\"hits\":{\"hits\":[");
        for (int i = 0; i < 200; i++) {
            full.append(i == 0 ? "" : ",").append(hit(String.format("v%03d", i), 1, "Old", "old"));
        }
        full.append("]}}");
        server.expect(requestTo(BASE + "/videos/_search"))
                .andExpect(jsonPath("$.search_after").doesNotExist())
                .andRespond(withSuccess(full.toString(), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/videos/_bulk"))
                .andRespond(withSuccess("{\"errors\":false}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/videos/_search"))
                .andExpect(jsonPath("$.search_after[0]").value("v199"))
                .andRespond(withSuccess(EMPTY_HITS, MediaType.APPLICATION_JSON));

        service.updateCreator("c1", "New", "new");

        server.verify();
    }

    @Test
    void aRewriteIsRefusedWhileTheIndexIsNotReady() {
        server.expect(requestTo(BASE + "/_index_template/videos-template")).andRespond(withServerError());

        assertThatThrownBy(() -> service.updateCreator("c1", "New", "new"))
                .isInstanceOf(SearchUnavailableException.class);
    }

    @Test
    void aPageReachingOverTheResultWindowIsCutShort() {
        expectIndexReady();
        server.expect(requestTo(BASE + "/videos/_search"))
                .andExpect(jsonPath("$.from").value(9980))
                .andExpect(jsonPath("$.size").value(20))
                .andRespond(withSuccess(EMPTY_HITS, MediaType.APPLICATION_JSON));

        service.search("dat", 9980, 21);

        server.verify();
    }

    @Test
    void aPageStartingPastTheResultWindowIsEmptyWithoutAsking() {
        assertThat(service.search("dat", 10_000, 21)).isEmpty();
        assertThat(service.byCreator("c1", 20_000, 21)).isEmpty();

        server.verify();
    }

    @Test
    void aQueryRefusedAsWrongIsNotReportedAsAnOutage() {
        expectIndexReady();
        server.expect(requestTo(BASE + "/videos/_search")).andRespond(withBadRequest());

        assertThatThrownBy(() -> service.search("dat", 0, 21))
                .isInstanceOf(HttpClientErrorException.BadRequest.class);
    }

    @Test
    void anOverloadedOrUnreachableClusterIsReportedAsAnOutage() {
        expectIndexReady();
        server.expect(requestTo(BASE + "/videos/_search"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        server.expect(requestTo(BASE + "/videos/_search"))
                .andRespond(withException(new IOException("connection refused")));

        assertThatThrownBy(() -> service.search("dat", 0, 21)).isInstanceOf(SearchUnavailableException.class);
        assertThatThrownBy(() -> service.search("dat", 0, 21)).isInstanceOf(SearchUnavailableException.class);

        server.verify();
    }

    @Test
    void aMissingIndexIsReportedAsAnOutageAndPreparedAgain() {
        expectIndexReady();
        server.expect(requestTo(BASE + "/videos/_search")).andRespond(withStatus(HttpStatus.NOT_FOUND));
        expectIndexReady();
        server.expect(requestTo(BASE + "/videos/_search"))
                .andRespond(withSuccess(EMPTY_HITS, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> service.search("dat", 0, 21)).isInstanceOf(SearchUnavailableException.class);
        nanoTime.addAndGet(Duration.ofSeconds(30).toNanos());
        service.search("dat", 0, 21);

        server.verify();
    }

    @Test
    void aFailedPreparationIsNotRepeatedBySearchesForThirtySeconds() {
        server.expect(requestTo(BASE + "/_index_template/videos-template")).andRespond(withServerError());
        server.expect(requestTo(BASE + "/videos/_search")).andRespond(withServerError());
        server.expect(requestTo(BASE + "/videos/_search")).andRespond(withServerError());
        expectIndexReady();
        server.expect(requestTo(BASE + "/videos/_search"))
                .andRespond(withSuccess(EMPTY_HITS, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> service.search("dat", 0, 21)).isInstanceOf(SearchUnavailableException.class);
        nanoTime.addAndGet(Duration.ofSeconds(29).toNanos());
        assertThatThrownBy(() -> service.search("dat", 0, 21)).isInstanceOf(SearchUnavailableException.class);
        nanoTime.addAndGet(Duration.ofSeconds(1).toNanos());
        service.search("dat", 0, 21);

        server.verify();
    }
}
