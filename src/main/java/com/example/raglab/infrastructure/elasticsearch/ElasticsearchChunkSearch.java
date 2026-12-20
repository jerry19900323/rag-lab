package com.example.raglab.infrastructure.elasticsearch;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import com.example.raglab.application.ChunkSearchHit;
import com.example.raglab.application.ChunkSearchRequest;
import com.example.raglab.application.DocumentProfileHit;
import com.example.raglab.application.PagedResult;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Executes scored keyword searches over indexed document chunks. */
@Component
public class ElasticsearchChunkSearch {
    private static final Logger logger = LoggerFactory.getLogger(ElasticsearchChunkSearch.class);

    private final ElasticsearchClient client;

    public ElasticsearchChunkSearch(ElasticsearchClient client) {
        this.client = client;
    }

    public PagedResult<ChunkSearchHit> search(ChunkSearchRequest parameters) {
        return execute(buildRequest(parameters), parameters);
    }

    /** Reads one already-authorized original chunk by its immutable document-generation identity. */
    public java.util.Optional<ChunkSearchHit> findExactChunk(String documentId,String ingestionId,int chunkIndex) {
        try {
            var response=client.search(request->request.index(RagChunkIndexDefinition.INDEX_ALIAS).size(1)
                    .query(query->query.bool(bool->bool
                            .filter(filter->filter.term(term->term.field("documentId").value(documentId)))
                            .filter(filter->filter.term(term->term.field("ingestionId").value(ingestionId)))
                            .filter(filter->filter.term(term->term.field("chunkIndex").value(chunkIndex))))),
                    ElasticsearchChunkDocument.class);
            return response.hits().hits().stream().map(this::toSearchHit).findFirst();
        } catch(Exception exception) {
            throw new ChunkSearchException("Could not read an evaluation evidence chunk",exception);
        }
    }

    public PagedResult<ChunkSearchHit> searchByVector(
            ChunkSearchRequest parameters, List<Float> vector, String modelKey) {
        return execute(buildVectorRequest(parameters, vector, modelKey), parameters);
    }

    public List<DocumentProfileHit> searchDocumentProfiles(String query, int size) {
        return searchDocumentProfiles(query, size, null);
    }

    public List<DocumentProfileHit> searchDocumentProfiles(String query, int size, String documentId) {
        return searchDocumentProfiles(query, size, documentId, java.util.Map.of());
    }

    public List<DocumentProfileHit> searchDocumentProfiles(String query, int size, String documentId,
            java.util.Map<String, String> metadataFilters) {
        return searchDocumentProfiles(query, size, documentId, metadataFilters, null);
    }

    public List<DocumentProfileHit> searchDocumentProfiles(String query, int size, String documentId,
            java.util.Map<String, String> metadataFilters, List<String> scopeIds) {
        if (query == null || query.isBlank() || size < 1 || size > 20)
            throw new IllegalArgumentException("A document-profile query and size from 1 to 20 are required");
        long startedNanos = System.nanoTime();
        logger.info("Document summary search started: indexAlias={}, size={}, documentId={}, query={}, "
                        + "metadataFilters={}", RagChunkIndexDefinition.INDEX_ALIAS, size, documentId, query,
                metadataFilters == null ? java.util.Map.of() : metadataFilters);
        try {
            SearchResponse<ElasticsearchChunkDocument> response = client.search(
                    buildDocumentProfileRequest(query, size, documentId, metadataFilters, scopeIds),
                    ElasticsearchChunkDocument.class);
            List<DocumentProfileHit> result = toProfiles(response.hits().hits());
            logger.info("Document summary search completed: candidateCount={}, elapsedMs={}", result.size(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
            result.forEach(profile -> logger.info("Document summary search hit: documentId={}, version={}, "
                            + "fileName={}, summary={}, metadataDescription={}, score={}", profile.documentId(),
                    profile.documentVersion(), profile.fileName(), profile.summary(), profile.metadataDescription(),
                    profile.score()));
            return result;
        } catch (IOException | RuntimeException exception) {
            logger.error("Document summary search failed: exceptionType={}, elapsedMs={}",
                    exception.getClass().getSimpleName(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
            throw new ChunkSearchException("Could not search document summaries", exception);
        }
    }

    /** 通过已注册 Metadata 的精确值独立召回文档，不依赖摘要是否命中。 */
    public List<DocumentProfileHit> searchDocumentProfilesByMetadata(int size, String documentId,
            java.util.Map<String, String> metadataFilters) {
        return searchDocumentProfilesByMetadata(size, documentId, metadataFilters, null);
    }

    public List<DocumentProfileHit> searchDocumentProfilesByMetadata(int size, String documentId,
            java.util.Map<String, String> metadataFilters, List<String> scopeIds) {
        if (size < 1 || size > 20 || metadataFilters == null || metadataFilters.isEmpty()) return List.of();
        long startedNanos = System.nanoTime();
        logger.info("Document metadata candidate search started: size={}, documentScoped={}, filterFields={}",
                size, documentId != null, metadataFilters.keySet());
        try {
            SearchResponse<ElasticsearchChunkDocument> response = client.search(
                    buildDocumentMetadataRequest(size, documentId, metadataFilters, scopeIds),
                    ElasticsearchChunkDocument.class);
            List<DocumentProfileHit> result = toProfiles(response.hits().hits());
            logger.info("Document metadata candidate search completed: candidateCount={}, elapsedMs={}",
                    result.size(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
            return result;
        } catch (IOException | RuntimeException exception) {
            logger.error("Document metadata candidate search failed: documentScoped={}, filterFields={}, "
                            + "exceptionType={}, elapsedMs={}", documentId != null, metadataFilters.keySet(),
                    exception.getClass().getSimpleName(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos), exception);
            throw new ChunkSearchException("Could not search document metadata", exception);
        }
    }

    /**
     * 使用用户原始问题中提取的词项独立召回文档。词项只与已配置的 Metadata 字段做精确匹配，
     * 任一命中即可成为候选；它们不是后续 Chunk 检索的硬过滤条件。
     */
    public List<DocumentProfileHit> searchDocumentProfilesByMetadataTerms(int size, String documentId,
            java.util.Map<String, List<String>> termsByField) {
        return searchDocumentProfilesByMetadataTerms(size, documentId, termsByField, null);
    }

    public List<DocumentProfileHit> searchDocumentProfilesByMetadataTerms(int size, String documentId,
            java.util.Map<String, List<String>> termsByField, List<String> scopeIds) {
        if (size < 1 || size > 20 || termsByField == null || termsByField.isEmpty()) return List.of();
        long startedNanos = System.nanoTime();
        int termCount = termsByField.values().stream().mapToInt(List::size).sum();
        logger.info("Document metadata term search started: indexAlias={}, size={}, documentId={}, "
                        + "termsByField={}", RagChunkIndexDefinition.INDEX_ALIAS, size, documentId, termsByField);
        try {
            SearchResponse<ElasticsearchChunkDocument> response = client.search(
                    buildDocumentMetadataTermsRequest(size, documentId, termsByField, scopeIds),
                    ElasticsearchChunkDocument.class);
            List<DocumentProfileHit> result = toProfiles(response.hits().hits());
            logger.info("Document metadata term search completed: candidateCount={}, elapsedMs={}", result.size(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
            result.forEach(profile -> logger.info("Document metadata term search hit: documentId={}, version={}, "
                            + "fileName={}, summary={}, metadataDescription={}, score={}", profile.documentId(),
                    profile.documentVersion(), profile.fileName(), profile.summary(), profile.metadataDescription(),
                    profile.score()));
            return result;
        } catch (IOException | RuntimeException exception) {
            logger.error("Document metadata term search failed: documentScoped={}, fieldCount={}, termCount={}, "
                            + "exceptionType={}, elapsedMs={}", documentId != null, termsByField.size(), termCount,
                    exception.getClass().getSimpleName(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos), exception);
            throw new ChunkSearchException("Could not search document metadata terms", exception);
        }
    }

    SearchRequest buildDocumentMetadataTermsRequest(int size, String documentId,
            java.util.Map<String, List<String>> termsByField) {
        return buildDocumentMetadataTermsRequest(size, documentId, termsByField, null);
    }

    SearchRequest buildDocumentMetadataTermsRequest(int size, String documentId,
            java.util.Map<String, List<String>> termsByField, List<String> scopeIds) {
        return new SearchRequest.Builder().index(RagChunkIndexDefinition.INDEX_ALIAS).size(size)
                .query(query -> query.bool(bool -> {
                    bool.filter(filter -> filter.term(term -> term.field("documentProfile").value(true)));
                    if (documentId != null)
                        bool.filter(filter -> filter.term(term -> term.field("documentId").value(documentId)));
                    addScopeFilter(bool, scopeIds);
                    termsByField.forEach((field, terms) -> terms.forEach(value ->
                            bool.should(clause -> clause.term(term -> term
                                    .field("metadataFilter." + field).value(value)))));
                    bool.minimumShouldMatch("1");
                    return bool;
                })).build();
    }

    SearchRequest buildDocumentMetadataRequest(int size, String documentId,
            java.util.Map<String, String> metadataFilters) {
        return buildDocumentMetadataRequest(size, documentId, metadataFilters, null);
    }

    SearchRequest buildDocumentMetadataRequest(int size, String documentId,
            java.util.Map<String, String> metadataFilters, List<String> scopeIds) {
        return new SearchRequest.Builder().index(RagChunkIndexDefinition.INDEX_ALIAS).size(size)
                .query(query -> query.bool(bool -> {
                    bool.filter(filter -> filter.term(term -> term.field("documentProfile").value(true)));
                    if (documentId != null)
                        bool.filter(filter -> filter.term(term -> term.field("documentId").value(documentId)));
                    addScopeFilter(bool, scopeIds);
                    addMetadataFilters(bool, metadataFilters);
                    return bool;
                })).build();
    }

    private List<DocumentProfileHit> toProfiles(List<Hit<ElasticsearchChunkDocument>> hits) {
        return hits.stream().filter(hit -> hit.source() != null && hit.source().documentProfile())
                .map(hit -> new DocumentProfileHit(hit.source().documentId(), hit.source().ingestionId(),
                        hit.source().fileName(), hit.source().documentSummary(),
                        hit.source().metadataDescription(),
                        stringMetadata(hit.source().systemMetadata(), "summary_status"),
                        stringMetadata(hit.source().systemMetadata(), "summary_coverage"),
                        hit.score() == null ? 0.0 : hit.score()))
                .toList();
    }

    SearchRequest buildDocumentProfileRequest(String query, int size) {
        return buildDocumentProfileRequest(query, size, null);
    }

    SearchRequest buildDocumentProfileRequest(String query, int size, String documentId) {
        return buildDocumentProfileRequest(query, size, documentId, java.util.Map.of());
    }

    SearchRequest buildDocumentProfileRequest(String query, int size, String documentId,
            java.util.Map<String, String> metadataFilters) {
        return buildDocumentProfileRequest(query, size, documentId, metadataFilters, null);
    }

    SearchRequest buildDocumentProfileRequest(String query, int size, String documentId,
            java.util.Map<String, String> metadataFilters, List<String> scopeIds) {
        return new SearchRequest.Builder()
                .index(RagChunkIndexDefinition.INDEX_ALIAS)
                .size(size)
                .query(q -> q.bool(bool -> {
                    bool.filter(filter -> filter.term(term -> term.field("documentProfile").value(true)))
                            .should(should -> should.match(match -> match.field("documentSummary").query(query)))
                            .should(should -> should.match(match -> match.field("metadataDescription").query(query)))
                            .minimumShouldMatch("1");
                    if (documentId != null)
                        bool.filter(filter -> filter.term(term -> term.field("documentId").value(documentId)));
                    addScopeFilter(bool, scopeIds);
                    addMetadataFilters(bool, metadataFilters);
                    return bool;
                }))
                .build();
    }

    private PagedResult<ChunkSearchHit> execute(SearchRequest request, ChunkSearchRequest parameters) {
        long startedNanos = System.nanoTime();
        try {
            SearchResponse<ElasticsearchChunkDocument> response = client.search(
                    request, ElasticsearchChunkDocument.class);
            List<ChunkSearchHit> items = response.hits().hits().stream()
                    .filter(hit -> hit.source() != null)
                    .map(this::toSearchHit)
                    .toList();
            long total = response.hits().total() == null ? items.size() : response.hits().total().value();
            String totalRelation = response.hits().total() == null ? "UNKNOWN"
                    : response.hits().total().relation().toString();
            logger.info("Document chunk search completed: candidateCount={}, totalHits={}, page={}, pageSize={}, "
                            + "documentScoped={}, metadataFilterCount={}, elapsedMs={}", items.size(), total,
                    parameters.page(), parameters.size(), parameters.documentId() != null,
                    parameters.metadataFilters().size(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
            return PagedResult.of(items, parameters.page(), parameters.size(), total, totalRelation);
        } catch (IOException | RuntimeException exception) {
            logger.error("Document chunk search failed: page={}, pageSize={}, documentScoped={}, "
                            + "metadataFilterCount={}, exceptionType={}, elapsedMs={}", parameters.page(),
                    parameters.size(), parameters.documentId() != null, parameters.metadataFilters().size(),
                    exception.getClass().getSimpleName(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
            throw new ChunkSearchException("Could not search document chunks", exception);
        }
    }

    SearchRequest buildVectorRequest(ChunkSearchRequest parameters, List<Float> vector, String modelKey) {
        int k = (parameters.page() + 1) * parameters.size();
        return new SearchRequest.Builder()
                .index(RagChunkIndexDefinition.INDEX_ALIAS)
                .from(parameters.page() * parameters.size())
                .size(parameters.size())
                .knn(knn -> {
                    knn.field("embedding").queryVector(vector)
                            .k(k).numCandidates(Math.min(10_000, Math.max(100, k * 2)))
                            .filter(filter -> filter.term(term -> term.field("embeddingModelKey").value(modelKey)));
                    if (parameters.documentId() != null) {
                        knn.filter(filter -> filter.term(term -> term.field("documentId")
                                .value(parameters.documentId())));
                    }
                    if (parameters.documentVersion() != null) {
                        knn.filter(filter -> filter.term(term -> term.field("ingestionId")
                                .value(parameters.documentVersion())));
                    }
                    if (parameters.scopeIds() != null) {
                        knn.filter(filter -> filter.terms(terms -> terms.field("documentId").terms(values ->
                                values.value(parameters.scopeIds().stream()
                                        .map(co.elastic.clients.elasticsearch._types.FieldValue::of).toList()))));
                    }
                    if (parameters.scopeVersions() != null)
                        knn.filter(filter -> filter.bool(authorizedGenerations(parameters.scopeVersions())));
                    for (var entry : parameters.metadataFilters().entrySet()) {
                        knn.filter(filter -> filter.term(term -> term.field("metadataFilter." + entry.getKey())
                                .value(entry.getValue())));
                    }
                    return knn;
                })
                .build();
    }

    SearchRequest buildRequest(ChunkSearchRequest parameters) {
        SearchRequest.Builder request = new SearchRequest.Builder()
                .index(RagChunkIndexDefinition.INDEX_ALIAS)
                .from(parameters.page() * parameters.size())
                .size(parameters.size())
                .trackTotalHits(track -> track.enabled(true))
                .query(query -> query.bool(bool -> {
                    bool.must(must -> must.match(match -> match
                            .field("content")
                            .query(parameters.query())));
                    if (parameters.documentId() != null) {
                        bool.filter(filter -> filter.term(term -> term
                                .field("documentId")
                                .value(parameters.documentId())));
                    }
                    if (parameters.documentVersion() != null) {
                        bool.filter(filter -> filter.term(term -> term.field("ingestionId")
                                .value(parameters.documentVersion())));
                    }
                    addScopeFilter(bool, parameters.scopeIds());
                    if (parameters.scopeVersions() != null)
                        bool.filter(filter -> filter.bool(authorizedGenerations(parameters.scopeVersions())));
                    addMetadataFilters(bool, parameters.metadataFilters());
                    return bool;
                }));
        return request.build();
    }

    private void addMetadataFilters(co.elastic.clients.elasticsearch._types.query_dsl.BoolQuery.Builder bool,
            java.util.Map<String, String> filters) {
        if (filters == null) return;
        filters.forEach((field, value) -> bool.filter(filter -> filter.term(term -> term
                .field("metadataFilter." + field).value(value))));
    }

    private void addScopeFilter(co.elastic.clients.elasticsearch._types.query_dsl.BoolQuery.Builder bool,
            List<String> scopeIds) {
        if (scopeIds == null) return;
        if (scopeIds.isEmpty()) throw new IllegalArgumentException("An empty document scope cannot be searched");
        bool.filter(filter -> filter.terms(terms -> terms.field("documentId").terms(values ->
                values.value(scopeIds.stream().map(co.elastic.clients.elasticsearch._types.FieldValue::of).toList()))));
    }

    private co.elastic.clients.elasticsearch._types.query_dsl.BoolQuery
            authorizedGenerations(java.util.Map<String, String> versions) {
        var builder = new co.elastic.clients.elasticsearch._types.query_dsl.BoolQuery.Builder();
        versions.forEach((documentId, ingestionId) -> builder.should(should -> should.bool(pair -> pair
                .filter(filter -> filter.term(term -> term.field("documentId").value(documentId)))
                .filter(filter -> filter.term(term -> term.field("ingestionId").value(ingestionId))))));
        builder.minimumShouldMatch("1");
        return builder.build();
    }

    private ChunkSearchHit toSearchHit(Hit<ElasticsearchChunkDocument> hit) {
        ElasticsearchChunkDocument chunk = hit.source();
        return new ChunkSearchHit(
                chunk.documentId(), chunk.ingestionId(), chunk.fileName(), chunk.documentType(),
                chunk.chunkIndex(), chunk.content(), chunk.startOffset(), chunk.endOffset(),
                chunk.sourceReferences(), hit.score() == null ? 0.0 : hit.score());
    }

    private String stringMetadata(java.util.Map<String, Object> metadata, String key) {
        Object value = metadata == null ? null : metadata.get(key);
        return value == null ? null : value.toString();
    }
}
