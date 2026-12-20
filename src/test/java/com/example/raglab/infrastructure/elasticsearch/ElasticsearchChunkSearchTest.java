package com.example.raglab.infrastructure.elasticsearch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import com.example.raglab.application.ChunkSearchRequest;
import com.example.raglab.domain.SourceReference;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ElasticsearchChunkSearchTest {

    private final ElasticsearchClient client = mock(ElasticsearchClient.class);
    private final ElasticsearchChunkSearch search = new ElasticsearchChunkSearch(client);

    @Test
    void buildsScoredQueryWithDocumentFilterAndPagination() {
        SearchRequest request = search.buildRequest(new ChunkSearchRequest("  access policy  ", " guide ", 2, 10));

        assertThat(request.index()).containsExactly("rag_chunks");
        assertThat(request.from()).isEqualTo(20);
        assertThat(request.size()).isEqualTo(10);
        assertThat(request.trackTotalHits().enabled()).isTrue();
        assertThat(request.query().bool().must().get(0).match().field()).isEqualTo("content");
        assertThat(request.query().bool().must().get(0).match().query().stringValue()).isEqualTo("access policy");
        assertThat(request.query().bool().filter().get(0).term().field()).isEqualTo("documentId");
        assertThat(request.query().bool().filter().get(0).term().value().stringValue()).isEqualTo("guide");
    }

    @Test
    void searchesOnlyDocumentProfilesBeforeChunkRetrieval() {
        SearchRequest request = search.buildDocumentProfileRequest("李二龙的项目", 5);

        assertThat(request.index()).containsExactly("rag_chunks");
        assertThat(request.size()).isEqualTo(5);
        assertThat(request.query().bool().should()).hasSize(2);
        assertThat(request.query().bool().should()).extracting(should -> should.match().field())
                .containsExactly("documentSummary", "metadataDescription");
        assertThat(request.query().bool().minimumShouldMatch()).isEqualTo("1");
        assertThat(request.query().bool().filter().get(0).term().field()).isEqualTo("documentProfile");
        assertThat(request.query().bool().filter().get(0).term().value().booleanValue()).isTrue();
    }

    @Test
    void scopesEveryProfileRecallPathBeforeTopK() {
        List<String> ids = List.of("doc-a", "doc-b");
        SearchRequest summary = search.buildDocumentProfileRequest("question", 5, null,
                java.util.Map.of(), ids);
        SearchRequest metadata = search.buildDocumentMetadataRequest(5, null,
                java.util.Map.of("entity_names", "Device"), ids);
        SearchRequest terms = search.buildDocumentMetadataTermsRequest(5, null,
                java.util.Map.of("title", List.of("Device")), ids);
        for (SearchRequest request : List.of(summary, metadata, terms)) {
            var scope = request.query().bool().filter().stream().filter(filter -> filter.isTerms())
                    .findFirst().orElseThrow();
            assertThat(scope.terms().field()).isEqualTo("documentId");
            assertThat(scope.terms().terms().value()).extracting(value -> value.stringValue())
                    .containsExactly("doc-a", "doc-b");
        }
    }

    @Test
    void directSearchFiltersAuthorizedDocumentAndCurrentGenerationPairs() {
        var request = new ChunkSearchRequest("question", null, null, 0, 5, java.util.Map.of(),
                List.of("doc-a", "doc-b"), java.util.Map.of("doc-a", "ing-a", "doc-b", "ing-b"));
        SearchRequest lexical = search.buildRequest(request);
        SearchRequest vector = search.buildVectorRequest(request, List.of(0.1f, 0.2f), "model");

        var lexicalPairs = lexical.query().bool().filter().stream().filter(filter -> filter.isBool())
                .findFirst().orElseThrow().bool();
        assertThat(lexicalPairs.minimumShouldMatch()).isEqualTo("1");
        assertThat(lexicalPairs.should()).hasSize(2);
        assertThat(vector.knn().get(0).filter()).anyMatch(filter -> filter.isBool()
                && filter.bool().should().size() == 2);
        for (var pair : lexicalPairs.should()) {
            var terms = pair.bool().filter().stream().map(filter -> filter.term())
                    .collect(java.util.stream.Collectors.toMap(term -> term.field(),
                            term -> term.value().stringValue()));
            assertThat(terms.get("ingestionId")).isEqualTo(
                    terms.get("documentId").equals("doc-a") ? "ing-a" : "ing-b");
        }
        for (var pair : vector.knn().get(0).filter().stream().filter(filter -> filter.isBool())
                .findFirst().orElseThrow().bool().should()) {
            var terms = pair.bool().filter().stream().map(filter -> filter.term())
                    .collect(java.util.stream.Collectors.toMap(term -> term.field(),
                            term -> term.value().stringValue()));
            assertThat(terms.get("ingestionId")).isEqualTo(
                    terms.get("documentId").equals("doc-a") ? "ing-a" : "ing-b");
        }
    }

    @Test
    void combinesRegisteredMetadataFilterWithDocumentProfileFilter() {
        SearchRequest request = search.buildDocumentProfileRequest("payment architecture", 5, null,
                java.util.Map.of("system_name", "Payment Gateway"));

        assertThat(request.query().bool().filter()).extracting(filter -> filter.term().field())
                .contains("documentProfile", "metadataFilter.system_name");
        assertThat(request.query().bool().filter().get(1).term().value().stringValue())
                .isEqualTo("Payment Gateway");
    }

    @Test
    void buildsIndependentExactMetadataCandidateQueryWithoutSummaryQuery() {
        SearchRequest request = search.buildDocumentMetadataRequest(5, null,
                java.util.Map.of("entity_names", "Aurora Platform"));

        assertThat(request.size()).isEqualTo(5);
        assertThat(request.query().bool().must()).isEmpty();
        assertThat(request.query().bool().should()).isEmpty();
        assertThat(request.query().bool().filter()).extracting(filter -> filter.term().field())
                .containsExactly("documentProfile", "metadataFilter.entity_names");
        assertThat(request.query().bool().filter().get(1).term().value().stringValue())
                .isEqualTo("Aurora Platform");
    }

    @Test
    void buildsIndependentOrQueryFromRawQuestionMetadataTerms() {
        SearchRequest request = search.buildDocumentMetadataTermsRequest(5, null,
                java.util.Map.of("entity_names", List.of("李二龙"), "title", List.of("李二龙_Java")));

        assertThat(request.query().bool().filter()).extracting(filter -> filter.term().field())
                .containsExactly("documentProfile");
        assertThat(request.query().bool().should()).hasSize(2);
        assertThat(request.query().bool().should()).extracting(clause -> clause.term().field())
                .containsExactlyInAnyOrder("metadataFilter.entity_names", "metadataFilter.title");
        assertThat(request.query().bool().minimumShouldMatch()).isEqualTo("1");
    }

    @Test
    void buildsVectorSearchForTheConfiguredModelAndDocument() {
        SearchRequest request = search.buildVectorRequest(
                new ChunkSearchRequest("question", "guide", "ing-v2", 1, 10, java.util.Map.of()),
                List.of(0.1f, 0.2f), "CLOUDFLARE:account:model");

        assertThat(request.knn()).hasSize(1);
        assertThat(request.knn().get(0).field()).isEqualTo("embedding");
        assertThat(request.knn().get(0).queryVector()).containsExactly(0.1f, 0.2f);
        assertThat(request.knn().get(0).filter()).hasSize(3);
        assertThat(request.knn().get(0).filter().get(0).term().value().stringValue())
                .isEqualTo("CLOUDFLARE:account:model");
        assertThat(request.knn().get(0).filter().get(2).term().field()).isEqualTo("ingestionId");
        assertThat(request.knn().get(0).filter().get(2).term().value().stringValue()).isEqualTo("ing-v2");
    }

    @Test
    void filtersKeywordRetrievalToTheSummaryCandidateVersion() {
        SearchRequest request = search.buildRequest(new ChunkSearchRequest(
                "question", "guide", "ing-v2", 0, 10, java.util.Map.of()));

        assertThat(request.query().bool().filter()).hasSize(2);
        assertThat(request.query().bool().filter()).extracting(filter -> filter.term().field())
                .containsExactly("documentId", "ingestionId");
    }

    @Test
    void returnsSourceReferencesAndExactResultCount() throws Exception {
        SourceReference reference = new SourceReference(3, null, null, "Security", "PAGE");
        ElasticsearchChunkDocument chunk = new ElasticsearchChunkDocument(
                "guide", "ing-1", "guide.pdf", "PDF", "hash", 4,
                "Access policy", 13, 90, 103, List.of(reference), "content-hash",
                Instant.EPOCH, "v1");
        SearchResponse<ElasticsearchChunkDocument> response = new SearchResponse.Builder<ElasticsearchChunkDocument>()
                .took(1)
                .timedOut(false)
                .shards(shards -> shards.total(1).successful(1).failed(0))
                .hits(hits -> hits
                        .total(total -> total.value(21).relation(co.elastic.clients.elasticsearch.core.search.TotalHitsRelation.Eq))
                        .hits(hit -> hit.index("rag_chunks_v1").id("guide:ing-1:4")
                                .score(2.5).source(chunk)))
                .build();
        when(client.search(any(SearchRequest.class), eq(ElasticsearchChunkDocument.class)))
                .thenReturn(response);

        var result = search.search(new ChunkSearchRequest("access", null, 0, 10));

        assertThat(result.totalElements()).isEqualTo(21);
        assertThat(result.totalPages()).isEqualTo(3);
        assertThat(result.items()).hasSize(1);
        assertThat(result.items().get(0).sourceReferences()).containsExactly(reference);
        assertThat(result.items().get(0).score()).isEqualTo(2.5);
    }

    @Test
    void rejectsInvalidSearchParameters() {
        assertThatThrownBy(() -> new ChunkSearchRequest(" ", null, 0, 20))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ChunkSearchRequest("text", null, 500, 100))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("10000-result limit");
    }

    @Test
    void wrapsElasticsearchFailure() throws Exception {
        when(client.search(any(SearchRequest.class), eq(ElasticsearchChunkDocument.class)))
                .thenThrow(new IOException("unavailable"));

        assertThatThrownBy(() -> search.search(new ChunkSearchRequest("text", null, 0, 20)))
                .isInstanceOf(ChunkSearchException.class)
                .hasCauseInstanceOf(IOException.class);
    }
}
