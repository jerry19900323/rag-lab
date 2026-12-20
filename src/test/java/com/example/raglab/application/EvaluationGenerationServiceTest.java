package com.example.raglab.application;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class EvaluationGenerationServiceTest {
    private final EvaluationGenerationService service = new EvaluationGenerationService(mock(org.springframework.jdbc.core.JdbcTemplate.class),
            mock(EvaluationDatasetService.class),mock(EvaluationCaseDraftService.class),
            new EvaluationGenerationSettings(1,2,1,10,20,4,5,512,10000,100000,Duration.ofSeconds(10),Duration.ofMinutes(5)),
            mock(ModelSelectionResolver.class),mock(ChatCompletionClient.class),mock(DocumentScopeService.class),
            mock(DocumentMetadataQuery.class),mock(KnowledgeBaseService.class),mock(AccessPolicyService.class),
            mock(com.example.raglab.infrastructure.elasticsearch.ElasticsearchChunkSearch.class),mock(UserAccountStore.class),mock(EmbeddingService.class));
    @AfterEach void close(){service.shutdown();}

    @Test void parsesGeneratedCaseAndRequiresVerbatimSourceQuote(){
        String output="""
                {"cases":[{"name":"Factual case","difficulty":"MEDIUM","tags":["regression"],"language":"en","questionType":"SINGLE_FACT","turns":[{"question":"What is the stated period?","referenceAnswer":"A stated period.","expectedBehavior":"ANSWER","referenceFacts":[{"fact":"period","expectedValue":"17 units","expectedSupport":"SUPPORTED"}],"evidence":[{"sourceRef":"S1","quote":"The period is 17 units."}]}]}]}
                """;
        var parsed=service.parseAndValidate(output,Map.of("S1",chunk("The period is 17 units.")),1,false,null,false,false,5);
        assertEquals(1,parsed.size());
        assertEquals("SINGLE_FACT",parsed.get(0).questionType());
        assertEquals("17 units",parsed.get(0).facts().get(0).value());
        assertEquals(List.of("S1"),parsed.get(0).turns().get(0).sourceRefs());
    }

    @Test void rejectsUnknownSourceReferenceAndFabricatedQuote(){
        String unknown=output("S9","The period is 17 units.");
        assertEquals("UNKNOWN_SOURCE_REFERENCE",assertThrows(IllegalArgumentException.class,
                ()->service.parseAndValidate(unknown,Map.of("S1",chunk("The period is 17 units.")),1,false,null,false,false,5)).getMessage());
        String fabricated=output("S1","The period is 18 units.");
        assertEquals("QUOTE_NOT_FOUND_IN_SOURCE_WINDOW",assertThrows(IllegalArgumentException.class,
                ()->service.parseAndValidate(fabricated,Map.of("S1",chunk("The period is 17 units.")),1,false,null,false,false,5)).getMessage());
    }

    @Test void rejectsTruncatedJsonInvalidEnumsAndExcessCases(){
        assertEquals("INVALID_GENERATION_JSON",assertThrows(IllegalArgumentException.class,
                ()->service.parseAndValidate("{\"cases\":[",Map.of("S1",chunk("x")),1,false,null,false,false,5)).getMessage());
        String bad=output("S1","The period is 17 units.").replace("MEDIUM","EXTREME");
        assertEquals("INVALID_DIFFICULTY_OR_QUESTION_TYPE",assertThrows(IllegalArgumentException.class,
                ()->service.parseAndValidate(bad,Map.of("S1",chunk("The period is 17 units.")),1,false,null,false,false,5)).getMessage());
        String two=output("S1","The period is 17 units.").replace("\"cases\":[{","\"cases\":[{\"name\":\"second\",\"difficulty\":\"EASY\",\"tags\":[],\"language\":\"en\",\"questionType\":\"SINGLE_FACT\",\"turns\":[{\"question\":\"q\",\"referenceAnswer\":\"a\",\"expectedBehavior\":\"ANSWER\",\"referenceFacts\":[{\"fact\":\"f\",\"expectedValue\":\"v\",\"expectedSupport\":\"SUPPORTED\"}],\"evidence\":[{\"sourceRef\":\"S1\",\"quote\":\"The period is 17 units.\"}]}]},{");
        assertThrows(IllegalArgumentException.class,()->service.parseAndValidate(two,Map.of("S1",chunk("The period is 17 units.")),1,false,null,false,false,5));
    }

    @Test void preservesOrderedMultiTurnOutput(){
        String output="""
                {"cases":[{"name":"Follow up","difficulty":"EASY","tags":[],"language":"zh","questionType":"MULTI_TURN_FOLLOW_UP","turns":[{"question":"First?","referenceAnswer":"One.","expectedBehavior":"ANSWER","referenceFacts":[{"fact":"first","expectedValue":"one","expectedSupport":"SUPPORTED"}],"evidence":[{"sourceRef":"S1","quote":"First fact."}]},{"question":"Then?","referenceAnswer":"Two.","expectedBehavior":"ANSWER","referenceFacts":[{"fact":"second","expectedValue":"two","expectedSupport":"SUPPORTED"}],"evidence":[{"sourceRef":"S1","quote":"Second fact."}]}]}]}
                """;
        var parsed=service.parseAndValidate(output,Map.of("S1",chunk("First fact. Second fact.")),1,false,null,false,false,5);
        assertEquals(List.of("First?","Then?"),parsed.get(0).turns().stream().map(EvaluationGenerationService.GeneratedTurn::question).toList());
    }

    @Test void rejectsCrossDocumentEvidenceAndDisabledRefusalCases(){
        String cross="""
                {"cases":[{"name":"Cross","difficulty":"HARD","tags":[],"language":"en","questionType":"MULTI_DOCUMENT","turns":[{"question":"Compare?","referenceAnswer":"A.","expectedBehavior":"ANSWER","referenceFacts":[{"fact":"comparison","expectedValue":"A","expectedSupport":"SUPPORTED"}],"evidence":[{"sourceRef":"S1","quote":"Source one."},{"sourceRef":"S2","quote":"Source two."}]}]}]}
                """;
        Map<String,ChunkSearchHit> sources=Map.of("S1",chunk("Source one."),"S2",new ChunkSearchHit("doc-2","ing-2","two.txt","txt",0,"Source two.",0,11,List.of(),1));
        assertEquals("CROSS_DOCUMENT_CASE_NOT_ENABLED",assertThrows(IllegalArgumentException.class,
                ()->service.parseAndValidate(cross,sources,1,false,null,false,false,5)).getMessage());
        assertEquals(1,service.parseAndValidate(cross,sources,1,true,null,false,false,5).size());
        String refusal=output("S1","The period is 17 units.").replace("\"expectedBehavior\":\"ANSWER\"","\"expectedBehavior\":\"REFUSE\"");
        assertEquals("NO_ANSWER_BEHAVIOR_NOT_ENABLED",assertThrows(IllegalArgumentException.class,
                ()->service.parseAndValidate(refusal,Map.of("S1",chunk("The period is 17 units.")),1,false,null,false,false,5)).getMessage());
    }

    @Test void preservesExplicitChunkRangesAndRejectsStaleIndexes(){
        var ranges=List.of(new EvaluationGenerationService.ChunkRange("doc",2,4),
                new EvaluationGenerationService.ChunkRange("doc",4,5));
        assertEquals(List.of(2,3,4,5),EvaluationGenerationService.chunkIndexes(6,ranges));
        assertEquals("CHUNK_RANGE_OUTSIDE_CURRENT_INGESTION",assertThrows(IllegalArgumentException.class,
                ()->EvaluationGenerationService.chunkIndexes(5,ranges)).getMessage());
    }

    @Test void seededStratifiedSamplingIsReproducibleAndChangesWithSeed(){
        var first=EvaluationGenerationService.seededStratifiedIndexes(100,12,481,"doc-a","ing-3");
        var repeated=EvaluationGenerationService.seededStratifiedIndexes(100,12,481,"doc-a","ing-3");
        var changed=EvaluationGenerationService.seededStratifiedIndexes(100,12,482,"doc-a","ing-3");
        assertEquals(first,repeated);
        assertNotEquals(first,changed);
        assertEquals(12,first.size());
        assertEquals(first.size(),first.stream().distinct().count());
    }

    @Test void missingSeedIsGeneratedOnceAndThenRetainedByEffectiveRequest(){
        var request=new EvaluationGenerationService.CreateRequest("task",null,"dataset",List.of("kb"),List.of(),1,
                null,null,null,0,0,false,false,false,null);
        var effective=service.withDefaults(request);
        assertNotNull(effective.seed());
        assertEquals(effective.seed(),service.withDefaults(effective).seed());
        assertEquals(false,effective.semanticDuplicateCheck());
    }

    private static ChunkSearchHit chunk(String body){return new ChunkSearchHit("doc-1","ing-1","source.txt","txt",0,body,0,body.length(),List.of(),1.0);}
    private static String output(String source,String quote){return "{\"cases\":[{\"name\":\"case\",\"difficulty\":\"MEDIUM\",\"tags\":[],\"language\":\"en\",\"questionType\":\"SINGLE_FACT\",\"turns\":[{\"question\":\"q\",\"referenceAnswer\":\"a\",\"expectedBehavior\":\"ANSWER\",\"referenceFacts\":[{\"fact\":\"f\",\"expectedValue\":\"v\",\"expectedSupport\":\"SUPPORTED\"}],\"evidence\":[{\"sourceRef\":\""+source+"\",\"quote\":\""+quote+"\"}]}]}]}";}
}
