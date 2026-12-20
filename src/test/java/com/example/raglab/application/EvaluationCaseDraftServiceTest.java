package com.example.raglab.application;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.raglab.application.EvaluationCaseDraftService.HistoryRequest;
import com.example.raglab.application.EvaluationDatasetDtos.DatasetView;
import com.example.raglab.application.EvaluationDatasetDtos.DatasetStatus;
import com.example.raglab.application.EvaluationDatasetDtos.ScopeMode;
import com.example.raglab.application.EvaluationDatasetDtos.CaseInput;
import java.time.Duration;
import java.time.Instant;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.sql.ResultSet;
import java.sql.Timestamp;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.RowMapper;

class EvaluationCaseDraftServiceTest {
    @Test void globalDraftSearchUsesDatabasePagingAndInstitutionScope() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UserAccountStore users = mock(UserAccountStore.class);
        when(users.findById(7)).thenReturn(java.util.Optional.of(new AuthUser(7,"user","","User","ACTIVE","USER","dept-a","INTERNAL")));
        when(jdbc.queryForObject(anyString(),eq(Long.class),any(Object[].class))).thenReturn(1001L);
        when(jdbc.query(anyString(),any(RowMapper.class),any(Object[].class))).thenReturn(List.of());
        EvaluationCaseDraftService service = new EvaluationCaseDraftService(jdbc,mock(EvaluationDatasetService.class),
                mock(ConversationHistoryService.class),mock(ChatTraceService.class),mock(DocumentScopeService.class),
                mock(DocumentMetadataQuery.class),mock(EvaluationTaskService.class),users,
                new EvaluationCaseDraftSettings(30,20,90,false,1000000,16000));

        var page = service.search(7,EvaluationCaseDraftService.DraftSearchFilter.empty(),10,100);

        assertEquals(1001L,page.totalElements());
        assertEquals(10,page.page());assertEquals(100,page.size());assertTrue(page.items().isEmpty());
        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForObject(sql.capture(),eq(Long.class),any(Object[].class));
        assertTrue(sql.getValue().contains("JOIN rag_evaluation_datasets ds"));
        assertTrue(sql.getValue().contains("ds.department_id=?"));
        assertFalse(sql.getValue().contains("source_snapshot_json"));
        assertFalse(sql.getValue().contains("origin_reference_json"));
        verify(jdbc).query(argThat(value -> value.contains("ORDER BY d.updated_at DESC,d.target_dataset_id ASC,d.draft_id ASC")
                        && value.contains("LIMIT ? OFFSET ?")),any(RowMapper.class),any(Object[].class));
    }

    @Test void globalDraftSearchCombinesDatasetStatusOriginCreatorKeywordAndDateFilters() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class); UserAccountStore users = mock(UserAccountStore.class);
        when(users.findById(7)).thenReturn(java.util.Optional.of(new AuthUser(7,"user","","User","ACTIVE","USER","dept-a","INTERNAL")));
        when(jdbc.queryForObject(anyString(),eq(Long.class),any(Object[].class))).thenReturn(3L);
        when(jdbc.query(anyString(),any(RowMapper.class),any(Object[].class))).thenReturn(List.of());
        EvaluationCaseDraftService service = new EvaluationCaseDraftService(jdbc,mock(EvaluationDatasetService.class),
                mock(ConversationHistoryService.class),mock(ChatTraceService.class),mock(DocumentScopeService.class),
                mock(DocumentMetadataQuery.class),mock(EvaluationTaskService.class),users,
                new EvaluationCaseDraftSettings(30,20,90,false,1000000,16000));
        Instant from=Instant.parse("2026-01-01T00:00:00Z"), to=Instant.parse("2026-02-01T00:00:00Z");
        var filter=new EvaluationCaseDraftService.DraftSearchFilter(null,List.of("dataset-a","dataset-b"),null,
                "PENDING_REVIEW","AI_GENERATED",7L,"review_%",from,to,null,null,"createdAt","ASC");

        assertEquals(3L,service.search(7,filter,0,20).totalElements());
        org.mockito.ArgumentCaptor<String> countSql=org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForObject(countSql.capture(),eq(Long.class),any(Object[].class));
        String where=countSql.getValue().substring(countSql.getValue().indexOf(" FROM "));
        assertTrue(where.contains("d.target_dataset_id IN (?,?)"));
        assertTrue(where.contains("d.review_status=?"));assertTrue(where.contains("d.origin_type=?"));
        assertTrue(where.contains("d.created_by=?"));assertTrue(where.contains("CAST(d.content_json AS CHAR) LIKE ? ESCAPE '!'"));
        assertTrue(where.contains("d.created_at>=?")&&where.contains("d.created_at<?"));
        org.mockito.ArgumentCaptor<String> listSql=org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(listSql.capture(),any(RowMapper.class),any(Object[].class));
        String listQuery=listSql.getValue();
        assertEquals(where,listQuery.substring(listQuery.indexOf(" FROM "),listQuery.indexOf(" ORDER BY ")));
        assertTrue(listSql.getValue().contains("ORDER BY d.created_at ASC,d.target_dataset_id ASC,d.draft_id ASC"));
        assertFalse(listQuery.contains("source_snapshot_json"));assertFalse(listQuery.contains("origin_reference_json"));
    }

    @Test void globalDraftSearchSupportsOneDatasetAndReviewStatusAlias() {
        JdbcTemplate jdbc=mock(JdbcTemplate.class);UserAccountStore users=mock(UserAccountStore.class);
        when(users.findById(7)).thenReturn(java.util.Optional.of(new AuthUser(7,"user","","User","ACTIVE","USER","dept-a","INTERNAL")));
        when(jdbc.queryForObject(anyString(),eq(Long.class),any(Object[].class))).thenReturn(0L);
        when(jdbc.query(anyString(),any(RowMapper.class),any(Object[].class))).thenReturn(List.of());
        EvaluationCaseDraftService service=new EvaluationCaseDraftService(jdbc,mock(EvaluationDatasetService.class),
                mock(ConversationHistoryService.class),mock(ChatTraceService.class),mock(DocumentScopeService.class),
                mock(DocumentMetadataQuery.class),mock(EvaluationTaskService.class),users,
                new EvaluationCaseDraftSettings(30,20,90,false,1000000,16000));
        service.search(7,new EvaluationCaseDraftService.DraftSearchFilter("dataset-one",List.of(),null,
                "APPROVED",null,null,null,null,null,null,null,null,null),0,20);
        org.mockito.ArgumentCaptor<String> sql=org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForObject(sql.capture(),eq(Long.class),any(Object[].class));
        assertTrue(sql.getValue().contains("d.target_dataset_id=?"));
        assertTrue(sql.getValue().contains("d.review_status=?"));
    }

    @Test void globalDraftSearchRejectsUnauthorizedIdentityAndInvalidPagingOrScopeCombination() {
        JdbcTemplate jdbc=mock(JdbcTemplate.class);UserAccountStore users=mock(UserAccountStore.class);
        when(users.findById(7)).thenReturn(java.util.Optional.of(new AuthUser(7,"user","","User","ACTIVE","USER","dept-a","INTERNAL")));
        EvaluationCaseDraftService service=new EvaluationCaseDraftService(jdbc,mock(EvaluationDatasetService.class),
                mock(ConversationHistoryService.class),mock(ChatTraceService.class),mock(DocumentScopeService.class),
                mock(DocumentMetadataQuery.class),mock(EvaluationTaskService.class),users,
                new EvaluationCaseDraftSettings(30,20,90,false,1000000,16000));
        assertThrows(IllegalArgumentException.class,()->service.search(7,EvaluationCaseDraftService.DraftSearchFilter.empty(),0,101));
        var conflicting=new EvaluationCaseDraftService.DraftSearchFilter("dataset-a",List.of("dataset-b"),null,null,null,null,null,null,null,null,null,null,null);
        assertThrows(IllegalArgumentException.class,()->service.search(7,conflicting,0,20));
        when(users.findById(8)).thenReturn(java.util.Optional.of(new AuthUser(8,"user2","","User","ACTIVE","USER",null,"INTERNAL")));
        assertThrows(AccessDeniedException.class,()->service.search(8,EvaluationCaseDraftService.DraftSearchFilter.empty(),0,20));
        verifyNoInteractions(jdbc);
    }

    @Test void omittedShareOriginContentPreservesStoredValueAndExplicitBooleansWin(){
        assertTrue(EvaluationCaseDraftService.resolveShareOriginContent(null,true));
        assertFalse(EvaluationCaseDraftService.resolveShareOriginContent(null,false));
        assertTrue(EvaluationCaseDraftService.resolveShareOriginContent(true,false));
        assertFalse(EvaluationCaseDraftService.resolveShareOriginContent(false,true));
        assertFalse(EvaluationCaseDraftService.resolveShareOriginContent(null,0));
        assertTrue(EvaluationCaseDraftService.resolveShareOriginContent(null,1));
        assertTrue(EvaluationCaseDraftService.storedShareOriginContent((byte)1));
        assertFalse(EvaluationCaseDraftService.storedShareOriginContent((byte)0));
    }

    @Test void revisionedBatchPublishRequiresOneInitialRevisionPerDatasetAndSortsLocksDeterministically(){
        Map<String,Long> revisions=EvaluationCaseDraftService.validateInitialDatasetRevisions(
                Map.of("dataset-b",9L,"dataset-a",4L),java.util.Set.of("dataset-a","dataset-b"));
        assertEquals(List.of("dataset-a","dataset-b"),List.copyOf(revisions.keySet()));
        assertThrows(IllegalArgumentException.class,()->EvaluationCaseDraftService.validateInitialDatasetRevisions(
                Map.of("dataset-a",4L),java.util.Set.of("dataset-a","dataset-b")));
        assertThrows(IllegalArgumentException.class,()->EvaluationCaseDraftService.validateInitialDatasetRevisions(
                Map.of("dataset-a",4L,"dataset-b",9L,"dataset-c",2L),java.util.Set.of("dataset-a","dataset-b")));
        assertThrows(IllegalArgumentException.class,()->EvaluationCaseDraftService.validateInitialDatasetRevisions(
                Map.of("dataset-a",0L),java.util.Set.of("dataset-a")));
    }

    @Test void updateKeepsStoredShareFlagWhenOmittedAndPersistsExplicitRevocation(){
        for (Boolean requested : new Boolean[] {null, Boolean.FALSE}) {
            JdbcTemplate jdbc=mock(JdbcTemplate.class);
            EvaluationDatasetService datasets=mock(EvaluationDatasetService.class);
            DatasetView dataset=new DatasetView("dataset","Dataset","","institution",7,ScopeMode.UNRESTRICTED,
                    DatasetStatus.DRAFT,4,List.of(),0,0,0,Instant.now(),Instant.now());
            when(datasets.get(7,"dataset")).thenReturn(dataset);
            Map<String,Object> row=new java.util.LinkedHashMap<>();
            row.put("draft_id","draft");row.put("institution_id","institution");row.put("target_dataset_id","dataset");
            row.put("origin_type","CHAT_HISTORY");row.put("origin_reference_json","{}");row.put("content_json","{}");
            row.put("source_snapshot_json","{\"answer\":\"private\"}");row.put("share_origin_content",true);
            row.put("review_status","DRAFT");row.put("revision",1L);row.put("created_by",7L);
            row.put("reviewed_by",null);row.put("reviewed_at",null);row.put("review_note",null);
            row.put("published_case_id",null);row.put("expected_dataset_revision",4L);row.put("expires_at",null);
            row.put("created_at",null);row.put("updated_at",null);
            when(jdbc.query(anyString(),any(ResultSetExtractor.class),any(Object[].class))).thenAnswer(invocation->{
                ResultSetExtractor<?> extractor=invocation.getArgument(1);ResultSet rs=mock(ResultSet.class);
                when(rs.next()).thenReturn(true);when(rs.getObject(anyString())).thenAnswer(read->row.get(read.getArgument(0)));
                return extractor.extractData(rs);
            });
            when(jdbc.update(anyString(),any(Object[].class))).thenAnswer(invocation->{
                String sql=invocation.getArgument(0);Object[] args=java.util.Arrays.copyOfRange(invocation.getArguments(),1,invocation.getArguments().length);
                if(sql.startsWith("UPDATE rag_evaluation_case_drafts SET content_json=")){
                    row.put("content_json",args[0]);row.put("share_origin_content",args[1]);row.put("revision",args[2]);
                }
                return 1;
            });
            EvaluationCaseDraftService service=new EvaluationCaseDraftService(jdbc,datasets,mock(ConversationHistoryService.class),
                    mock(ChatTraceService.class),mock(DocumentScopeService.class),mock(DocumentMetadataQuery.class),
                    mock(EvaluationTaskService.class),mock(UserAccountStore.class),new EvaluationCaseDraftSettings(30,20,90,false,1000000,16000));
            CaseInput input=new CaseInput("C-1","Case","",null,List.of(),false,0,
                    List.of(new EvaluationDatasetDtos.TurnInput(1,"Question",true,null,null,null,List.of(),List.of(),List.of(),"",List.of())),1L);

            Map<String,Object> response=service.update(7,"draft",1,input,requested);

            assertEquals(requested==null?true:false,response.get("shareOriginContent"));
            assertEquals(requested==null?true:false,row.get("share_origin_content"));
            assertEquals(2L,response.get("revision"));
        }
    }

    @Test void historyPreviewUsesStableRequestLinkAndKeepsRawQuestionSeparateFromRewrite(){
        JdbcTemplate jdbc=mock(JdbcTemplate.class);EvaluationDatasetService datasets=mock(EvaluationDatasetService.class);
        ConversationHistoryService history=mock(ConversationHistoryService.class);ChatTraceService traces=mock(ChatTraceService.class);
        DocumentScopeService scope=mock(DocumentScopeService.class);DocumentMetadataQuery documents=mock(DocumentMetadataQuery.class);
        EvaluationTaskService tasks=mock(EvaluationTaskService.class);UserAccountStore users=mock(UserAccountStore.class);
        DatasetView dataset=new DatasetView("dataset","Dataset","","institution",7,ScopeMode.UNRESTRICTED,DatasetStatus.DRAFT,4,List.of(),0,0,0,Instant.now(),Instant.now());
        when(datasets.get(7,"dataset")).thenReturn(dataset);when(history.totalTurns(7,"conversation")).thenReturn(1L);
        ConversationHistoryService.Turn turn=new ConversationHistoryService.Turn("Original user wording","Assistant answer",List.of(),true,"turn-1","request-1",Instant.now().toString(),1L);
        when(history.findContinuousTurns(7,"conversation",List.of("request-1"))).thenReturn(List.of(turn));
        ChatTraceService.Trace trace=new ChatTraceService.Trace("request-1","Original user wording","COMPLETED","start","end",List.of(
                Map.of("step","route_decided","provisionalRoute","DOCUMENT"),
                Map.of("step","route_selected","route","DOCUMENT"),
                Map.of("step","retrieval_question","retrievalQuery","Rewritten retrieval query")),null,List.of(),true);
        when(traces.findByRequestId(7,"conversation","request-1")).thenReturn(trace);
        when(jdbc.queryForObject(anyString(),eq(Long.class),any(Object[].class))).thenReturn(0L);
        EvaluationCaseDraftService service=new EvaluationCaseDraftService(jdbc,datasets,history,traces,scope,documents,tasks,users,
                new EvaluationCaseDraftSettings(30,20,90,false,1000000,16000));

        Map<String,Object> preview=service.previewHistory(7,new HistoryRequest("dataset","conversation",List.of("request-1"),List.of(),false));

        @SuppressWarnings("unchecked") List<Map<String,Object>> turns=(List<Map<String,Object>>)preview.get("turns");
        assertEquals("Original user wording",turns.get(0).get("originalQuestion"));
        assertEquals("Rewritten retrieval query",turns.get(0).get("retrievalQuestion"));
        assertEquals("DOCUMENT",turns.get(0).get("actualRoute"));
        assertEquals("EMPTY_UNLESS_USER_EXPLICITLY_SELECTS_ORIGINAL_ANSWER_DRAFT",preview.get("referenceAnswerPolicy"));
        assertEquals("Assistant answer",turns.get(0).get("originalAnswer"));
        verify(history).findContinuousTurns(7,"conversation",List.of("request-1"));
        verifyNoInteractions(tasks);
    }

    @Test void missingStableHistoryLinkFailsClosedInsteadOfMatchingByTextOrPosition(){
        ConversationHistoryService history=mock(ConversationHistoryService.class);
        EvaluationCaseDraftService service=new EvaluationCaseDraftService(mock(JdbcTemplate.class),mock(EvaluationDatasetService.class),history,
                mock(ChatTraceService.class),mock(DocumentScopeService.class),mock(DocumentMetadataQuery.class),mock(EvaluationTaskService.class),
                mock(UserAccountStore.class),new EvaluationCaseDraftSettings(30,20,90,false,1000000,16000));
        when(history.totalTurns(7,"conversation")).thenReturn(5L);
        when(history.findContinuousTurns(7,"conversation",List.of("legacy-request"))).thenReturn(List.of());
        assertThrows(IllegalArgumentException.class,()->service.previewHistory(7,new HistoryRequest("dataset","conversation",List.of("legacy-request"),List.of(),false)));
    }

    @Test void scoredTurnsMustBeAUniqueSubsetOfTheSelectedContinuousRange(){
        EvaluationCaseDraftService service=new EvaluationCaseDraftService(mock(JdbcTemplate.class),mock(EvaluationDatasetService.class),
                mock(ConversationHistoryService.class),mock(ChatTraceService.class),mock(DocumentScopeService.class),
                mock(DocumentMetadataQuery.class),mock(EvaluationTaskService.class),mock(UserAccountStore.class),
                new EvaluationCaseDraftSettings(30,20,90,false,1000000,16000));
        assertThrows(IllegalArgumentException.class,()->service.previewHistory(7,
                new HistoryRequest("dataset","conversation",List.of("request-1"),List.of("request-outside"),false)));
        assertThrows(IllegalArgumentException.class,()->service.previewHistory(7,
                new HistoryRequest("dataset","conversation",List.of("request-1"),List.of("request-1","request-1"),false)));
    }

    @Test void redisFailureIsNotMisreportedAsAConversationPermissionFailure(){
        ConversationHistoryService history=mock(ConversationHistoryService.class);
        when(history.totalTurns(7,"conversation")).thenThrow(new IllegalStateException("redis unavailable"));
        EvaluationCaseDraftService service=new EvaluationCaseDraftService(mock(JdbcTemplate.class),mock(EvaluationDatasetService.class),history,
                mock(ChatTraceService.class),mock(DocumentScopeService.class),mock(DocumentMetadataQuery.class),mock(EvaluationTaskService.class),
                mock(UserAccountStore.class),new EvaluationCaseDraftSettings(30,20,90,false,1000000,16000));
        IllegalStateException error=assertThrows(IllegalStateException.class,()->service.previewHistory(7,
                new HistoryRequest("dataset","conversation",List.of("request-1"),List.of(),false)));
        assertEquals("redis unavailable",error.getMessage());
    }

    @Test void onlyPassingResultsRequireExplicitConfirmationForRegressionDrafting(){
        assertFalse(EvaluationCaseDraftService.requiresSuccessfulConfirmation(
                EvaluationTaskDtos.ExecutionStatus.SUCCESS,EvaluationTaskDtos.ScoreStatus.FAIL,null));
        assertFalse(EvaluationCaseDraftService.requiresSuccessfulConfirmation(
                EvaluationTaskDtos.ExecutionStatus.SUCCESS,EvaluationTaskDtos.ScoreStatus.REVIEW_REQUIRED,null));
        assertFalse(EvaluationCaseDraftService.requiresSuccessfulConfirmation(
                EvaluationTaskDtos.ExecutionStatus.ERROR,EvaluationTaskDtos.ScoreStatus.ERROR,null));
        assertTrue(EvaluationCaseDraftService.requiresSuccessfulConfirmation(
                EvaluationTaskDtos.ExecutionStatus.SUCCESS,EvaluationTaskDtos.ScoreStatus.PASS,null));
        assertFalse(EvaluationCaseDraftService.requiresSuccessfulConfirmation(
                EvaluationTaskDtos.ExecutionStatus.SUCCESS,EvaluationTaskDtos.ScoreStatus.PASS,
                new EvaluationTaskDtos.ReviewRecord("FAIL","Confirmed regression",9,Instant.now())));
    }

    @Test void evaluationRegressionContextMustBeConsecutiveSameCaseAndImmediatelyPrecedeTarget(){
        var first=resultTurn("r1","case-a",1);
        var second=resultTurn("r2","case-a",2);
        var target=resultTurn("r3","case-a",3);
        assertEquals(List.of("r1","r2","r3"),EvaluationCaseDraftService.selectEvaluationResultContext(
                List.of(first,second,target),target,List.of("r2","r1"),5).stream()
                .map(EvaluationTaskDtos.TurnResultView::turnResultId).toList());
        assertThrows(IllegalArgumentException.class,()->EvaluationCaseDraftService.selectEvaluationResultContext(
                List.of(first,second,target),target,List.of("r1"),5));
        assertThrows(IllegalArgumentException.class,()->EvaluationCaseDraftService.selectEvaluationResultContext(
                List.of(first,resultTurn("other","case-b",2),target),target,List.of("other"),5));
    }

    private EvaluationTaskDtos.TurnResultView resultTurn(String id,String caseCode,int index){
        var expected=new EvaluationTaskDtos.TurnSnapshot("source-turn-"+index,index,"Question "+index,false,null,null,null,
                List.of(),List.of(),List.of(),"",List.of());
        return new EvaluationTaskDtos.TurnResultView(id,caseCode,"Case",index,EvaluationTaskDtos.ExecutionStatus.SUCCESS,
                EvaluationTaskDtos.ScoreStatus.PASS,null,null,null,null,List.of(),List.of(),List.of(),List.of(),null,
                null,null,null,null,null,null,null,null,null,null,null,Map.of(),expected);
    }

    @Test void sourceValidationChecksVersionScopeAndExactChunkWithoutLeakingDeniedIds(){
        JdbcTemplate jdbc=mock(JdbcTemplate.class);
        EvaluationDatasetService datasets=mock(EvaluationDatasetService.class);
        DocumentScopeService scopes=mock(DocumentScopeService.class);
        DocumentMetadataQuery documents=mock(DocumentMetadataQuery.class);
        ChunkSearchService chunks=mock(ChunkSearchService.class);
        DatasetView dataset=new DatasetView("dataset","Dataset","","dept",7,ScopeMode.SPECIFIC,
                DatasetStatus.DRAFT,4,List.of("kb"),0,0,0,Instant.now(),Instant.now());
        when(datasets.get(7,"dataset")).thenReturn(dataset);
        DocumentSummary document=new DocumentSummary("doc","source.txt","TEXT","hash",100,2,
                "ingestion","COMPLETED",Instant.now(),Instant.now(),null,null,null,"kb");
        when(documents.findDocument("doc")).thenReturn(java.util.Optional.of(document));
        when(scopes.canReadDocument(7,"doc")).thenReturn(true);
        when(jdbc.queryForObject(contains("rag_ingestions"),eq(Long.class),eq("doc"),eq("ingestion"))).thenReturn(1L);
        when(chunks.findExactChunk("doc","ingestion",1)).thenReturn(java.util.Optional.of(
                new ChunkSearchHit("doc","ingestion","source.txt","TEXT",1,"source text",0,11,List.of(),1.0)));
        EvaluationCaseDraftService service=draftService(jdbc,datasets,scopes,documents,chunks);
        var valid=service.validateSources(7,new EvaluationCaseDraftService.SourceValidationRequest("dataset",null,
                List.of(new EvaluationCaseDraftService.SourceValidationTurn(1,List.of(
                        new EvaluationDatasetDtos.ExpectedSourceInput("doc","source.txt",EvaluationDatasetDtos.VersionPolicy.FIXED,"ingestion",1))))));
        @SuppressWarnings("unchecked") List<Map<String,Object>> validRows=(List<Map<String,Object>>)valid.get("results");
        assertEquals("VALID",validRows.get(0).get("status"));
        verify(chunks).findExactChunk("doc","ingestion",1);

        when(scopes.canReadDocument(7,"secret-doc")).thenReturn(false);
        var denied=service.validateSources(7,new EvaluationCaseDraftService.SourceValidationRequest("dataset",null,
                List.of(new EvaluationCaseDraftService.SourceValidationTurn(2,List.of(
                        new EvaluationDatasetDtos.ExpectedSourceInput("secret-doc","private.txt",EvaluationDatasetDtos.VersionPolicy.CURRENT,null,null))))));
        @SuppressWarnings("unchecked") List<Map<String,Object>> deniedRows=(List<Map<String,Object>>)denied.get("results");
        assertEquals("NO_ACCESS",deniedRows.get(0).get("status"));
        assertFalse(deniedRows.get(0).containsKey("documentId"));
        assertFalse(deniedRows.get(0).containsKey("fileName"));
    }

    @Test void sourceValidationReportsScopeVersionAndChunkFailures(){
        JdbcTemplate jdbc=mock(JdbcTemplate.class);EvaluationDatasetService datasets=mock(EvaluationDatasetService.class);
        DocumentScopeService scopes=mock(DocumentScopeService.class);DocumentMetadataQuery documents=mock(DocumentMetadataQuery.class);
        ChunkSearchService chunks=mock(ChunkSearchService.class);
        DatasetView dataset=new DatasetView("dataset","Dataset","","dept",7,ScopeMode.SPECIFIC,
                DatasetStatus.DRAFT,4,List.of("kb"),0,0,0,Instant.now(),Instant.now());
        when(datasets.get(7,"dataset")).thenReturn(dataset);
        when(scopes.canReadDocument(7,"outside")).thenReturn(true);when(scopes.canReadDocument(7,"doc")).thenReturn(true);
        when(documents.findDocument("outside")).thenReturn(java.util.Optional.of(new DocumentSummary("outside","out.txt","TEXT","h",1,1,"ing","COMPLETED",Instant.now(),Instant.now(),null,null,null,"kb-other")));
        when(documents.findDocument("doc")).thenReturn(java.util.Optional.of(new DocumentSummary("doc","doc.txt","TEXT","h",1,1,"current","COMPLETED",Instant.now(),Instant.now(),null,null,null,"kb")));
        when(jdbc.queryForObject(contains("rag_ingestions"),eq(Long.class),eq("doc"),eq("gone"))).thenReturn(0L);
        when(jdbc.queryForObject(contains("rag_ingestions"),eq(Long.class),eq("doc"),eq("current"))).thenReturn(1L);
        when(chunks.findExactChunk("doc","current",9)).thenReturn(java.util.Optional.empty());
        EvaluationCaseDraftService service=draftService(jdbc,datasets,scopes,documents,chunks);
        List<EvaluationCaseDraftService.SourceValidationTurn> turns=List.of(
                new EvaluationCaseDraftService.SourceValidationTurn(1,List.of(new EvaluationDatasetDtos.ExpectedSourceInput("outside","out.txt",EvaluationDatasetDtos.VersionPolicy.CURRENT,null,null))),
                new EvaluationCaseDraftService.SourceValidationTurn(2,List.of(new EvaluationDatasetDtos.ExpectedSourceInput("doc","doc.txt",EvaluationDatasetDtos.VersionPolicy.FIXED,"gone",null))),
                new EvaluationCaseDraftService.SourceValidationTurn(3,List.of(new EvaluationDatasetDtos.ExpectedSourceInput("doc","doc.txt",EvaluationDatasetDtos.VersionPolicy.FIXED,"current",9))));
        @SuppressWarnings("unchecked") List<Map<String,Object>> rows=(List<Map<String,Object>>)service.validateSources(7,
                new EvaluationCaseDraftService.SourceValidationRequest("dataset",null,turns)).get("results");
        assertEquals(List.of("SCOPE_CONFLICT","VERSION_INVALID","CHUNK_NOT_FOUND"),rows.stream().map(row->row.get("status")).toList());
    }

    @Test void sourcePreviewReadsOnlyDraftBoundAuthorizedChunkAndHonorsLengthLimit(){
        JdbcTemplate jdbc=mock(JdbcTemplate.class);EvaluationDatasetService datasets=mock(EvaluationDatasetService.class);
        DocumentScopeService scopes=mock(DocumentScopeService.class);DocumentMetadataQuery documents=mock(DocumentMetadataQuery.class);
        ChunkSearchService chunks=mock(ChunkSearchService.class);
        DatasetView dataset=new DatasetView("dataset","Dataset","","dept",7,ScopeMode.UNRESTRICTED,
                DatasetStatus.DRAFT,4,List.of(),0,0,0,Instant.now(),Instant.now());
        when(datasets.get(7,"dataset")).thenReturn(dataset);
        Map<String,Object> draft=row("draft","dataset",7,caseJson("doc","ingestion",1));
        when(jdbc.query(anyString(),any(ResultSetExtractor.class),any(Object[].class))).thenAnswer(invocation->{
            ResultSetExtractor<?> extractor=invocation.getArgument(1);ResultSet rs=mock(ResultSet.class);when(rs.next()).thenReturn(true);
            when(rs.getObject(anyString())).thenAnswer(call->draft.get(call.getArgument(0)));return extractor.extractData(rs);
        });
        when(scopes.canReadDocument(7,"doc")).thenReturn(true);
        when(documents.findDocument("doc")).thenReturn(java.util.Optional.of(new DocumentSummary("doc","source.txt","TEXT","h",10,2,"ingestion","COMPLETED",Instant.now(),Instant.now(),null)));
        when(jdbc.queryForObject(contains("rag_ingestions"),eq(Long.class),eq("doc"),eq("ingestion"))).thenReturn(1L);
        when(chunks.findExactChunk("doc","ingestion",1)).thenReturn(java.util.Optional.of(
                new ChunkSearchHit("doc","ingestion","source.txt","TEXT",1,"0123456789",0,10,List.of(),1.0)));
        EvaluationCaseDraftService service=draftService(jdbc,datasets,scopes,documents,chunks);
        var preview=service.previewSources(7,new EvaluationCaseDraftService.SourcePreviewRequest("draft",
                List.of(new EvaluationCaseDraftService.SourceLocator(1,0)),5));
        @SuppressWarnings("unchecked") List<Map<String,Object>> items=(List<Map<String,Object>>)preview.get("items");
        assertEquals("01234",items.get(0).get("content"));assertEquals(true,items.get(0).get("truncated"));
        assertFalse(items.get(0).containsKey("sourceSnapshot"));
    }

    private EvaluationCaseDraftService draftService(JdbcTemplate jdbc,EvaluationDatasetService datasets,
            DocumentScopeService scopes,DocumentMetadataQuery documents,ChunkSearchService chunks){
        return new EvaluationCaseDraftService(jdbc,datasets,mock(ConversationHistoryService.class),
                mock(ChatTraceService.class),scopes,documents,mock(EvaluationTaskService.class),mock(UserAccountStore.class),
                new EvaluationCaseDraftSettings(30,20,90,false,1000000,16000),chunks);
    }

    private Map<String,Object> row(String id,String dataset,long userId,String content){
        Map<String,Object> values=new java.util.HashMap<>();values.put("draft_id",id);values.put("institution_id","dept");
        values.put("target_dataset_id",dataset);values.put("origin_type","MANUAL");values.put("origin_reference_json","{}");
        values.put("origin_hash","hash");values.put("content_json",content);values.put("source_snapshot_json","{}");
        values.put("share_origin_content",false);values.put("review_status","DRAFT");values.put("revision",1L);
        values.put("created_by",userId);values.put("reviewed_by",null);values.put("reviewed_at",null);
        values.put("review_note",null);values.put("published_case_id",null);values.put("expected_dataset_revision",4L);
        values.put("expires_at",Instant.now().plus(Duration.ofDays(1)));values.put("created_at",Timestamp.from(Instant.now()));
        values.put("updated_at",Timestamp.from(Instant.now()));return values;
    }

    private String caseJson(String documentId,String ingestionId,int chunkIndex){
        try{return new tools.jackson.databind.json.JsonMapper().writeValueAsString(new CaseInput("C-1","case","",
                EvaluationDatasetDtos.Difficulty.MEDIUM,List.of(),true,0,List.of(new EvaluationDatasetDtos.TurnInput(1,
                "Question",true,null,null,null,List.of(),List.of(),List.of(),"",List.of(new EvaluationDatasetDtos.ExpectedSourceInput(
                documentId,"source.txt",EvaluationDatasetDtos.VersionPolicy.FIXED,ingestionId,chunkIndex)))),4L));}
        catch(Exception failure){throw new IllegalStateException(failure);}
    }

    @Test void migrationAddsDraftAndAuditStorageWithoutRewritingExistingEvaluationRows() throws Exception {
        String migration=Files.readString(Path.of("src/main/resources/db/migration/V19__evaluation_case_drafts.sql"));
        assertTrue(migration.contains("CREATE TABLE rag_evaluation_case_drafts"));
        assertTrue(migration.contains("CREATE TABLE rag_evaluation_case_draft_reviews"));
        assertTrue(migration.contains("UNIQUE KEY uq_rag_eval_draft_origin"));
        assertTrue(migration.contains("REFERENCES rag_evaluation_cases (case_id) ON DELETE SET NULL"));
        assertFalse(migration.contains("UPDATE rag_evaluation_cases"));
        assertFalse(migration.contains("DROP TABLE"));
    }
}
