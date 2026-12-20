package com.example.raglab.application;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.raglab.application.EvaluationDatasetDtos.ReferenceFact;
import com.example.raglab.application.EvaluationDatasetDtos.ExpectedSourceView;
import com.example.raglab.application.EvaluationTaskDtos.*;
import java.time.Instant;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class EvaluationAnalyticsServiceTest {
    @Test void comparisonUsesStableCaseAndTurnButChecksFullInputSnapshot() {
        JdbcTemplate jdbc=mock(JdbcTemplate.class);EvaluationTaskService tasks=mock(EvaluationTaskService.class);
        EvaluationAnalyticsService service=new EvaluationAnalyticsService(jdbc,tasks,mock(UserAccountStore.class));
        when(tasks.get(7,"base")).thenReturn(task("base"));when(tasks.get(7,"control")).thenReturn(task("control"));
        when(jdbc.queryForMap(startsWith("SELECT snapshot_json"),any(Object[].class)))
                .thenReturn(Map.of("snapshot_json","{}","evaluation_policy_revision",1L,"evaluation_policy_snapshot_json","{}"))
                .thenReturn(Map.of("snapshot_json","{}","evaluation_policy_revision",1L,"evaluation_policy_snapshot_json","{}"));
        when(tasks.caseResults(eq(7L),anyString(),eq(0),eq(200),isNull(),isNull(),isNull()))
                .thenAnswer(invocation->PagedResult.of(List.of(result("same",1,"How long?","17 minutes")),0,200,1));
        Map<String,Object> response=service.compatibility(7,"base",List.of("control"),"STRICT");
        @SuppressWarnings("unchecked") List<Map<String,Object>> comparisons=(List<Map<String,Object>>)response.get("comparisons");
        assertEquals(1,comparisons.size());assertEquals(1,comparisons.get(0).get("matchedSamples"));
        @SuppressWarnings("unchecked") List<Map<String,Object>> diffs=(List<Map<String,Object>>)comparisons.get(0).get("caseDifferences");
        assertEquals("STABLE_PASS",diffs.get(0).get("status"));
    }

    @Test void zeroBaselineAndChangedReferenceAreNotReportedAsRegression() {
        JdbcTemplate jdbc=mock(JdbcTemplate.class);EvaluationTaskService tasks=mock(EvaluationTaskService.class);
        EvaluationAnalyticsService service=new EvaluationAnalyticsService(jdbc,tasks,mock(UserAccountStore.class));
        when(tasks.get(7,"base")).thenReturn(task("base"));when(tasks.get(7,"control")).thenReturn(task("control"));
        when(jdbc.queryForMap(startsWith("SELECT snapshot_json"),any(Object[].class)))
                .thenReturn(Map.of("snapshot_json","{}","evaluation_policy_revision",1L,"evaluation_policy_snapshot_json","{}"))
                .thenReturn(Map.of("snapshot_json","{}","evaluation_policy_revision",1L,"evaluation_policy_snapshot_json","{}"));
        when(tasks.caseResults(eq(7L),anyString(),eq(0),eq(200),isNull(),isNull(),isNull()))
                .thenAnswer(invocation->PagedResult.of(List.of(result("same",1,"Question","Reference A")),0,200,1))
                .thenAnswer(invocation->PagedResult.of(List.of(result("same",1,"Question","Reference B")),0,200,1));
        Map<String,Object> response=service.compatibility(7,"base",List.of("control"),"INTERSECTION");
        @SuppressWarnings("unchecked") List<Map<String,Object>> comparisons=(List<Map<String,Object>>)response.get("comparisons");
        assertEquals(1,comparisons.get(0).get("changedSamples"));assertEquals(0,comparisons.get(0).get("matchedSamples"));
        @SuppressWarnings("unchecked") List<Map<String,Object>> diffs=(List<Map<String,Object>>)comparisons.get(0).get("caseDifferences");
        assertEquals("CHANGED",diffs.get(0).get("status"));
    }

    @Test void taskCountIsLimitedToOneBaselineAndFourControls() {
        EvaluationAnalyticsService service=new EvaluationAnalyticsService(mock(JdbcTemplate.class),mock(EvaluationTaskService.class),mock(UserAccountStore.class));
        assertThrows(IllegalArgumentException.class,()->service.compatibility(1,"a",List.of("b","c","d","e","f"),"STRICT"));
        assertThrows(IllegalArgumentException.class,()->service.compatibility(1,"a",List.of("a"),"STRICT"));
    }

    @Test void comparisonChecksTheWholePriorTurnChainAndMigrationKeepsTaskReferences() throws Exception {
        JdbcTemplate jdbc=mock(JdbcTemplate.class);EvaluationTaskService tasks=mock(EvaluationTaskService.class);
        EvaluationAnalyticsService service=new EvaluationAnalyticsService(jdbc,tasks,mock(UserAccountStore.class));
        when(tasks.get(7,"base")).thenReturn(task("base"));when(tasks.get(7,"control")).thenReturn(task("control"));
        when(jdbc.queryForMap(startsWith("SELECT snapshot_json"),any(Object[].class)))
                .thenReturn(Map.of("snapshot_json","{}","evaluation_policy_revision",1L,"evaluation_policy_snapshot_json","{}"))
                .thenReturn(Map.of("snapshot_json","{}","evaluation_policy_revision",1L,"evaluation_policy_snapshot_json","{}"));
        when(tasks.caseResults(eq(7L),anyString(),eq(0),eq(200),isNull(),isNull(),isNull())).thenAnswer(invocation->{String taskId=invocation.getArgument(1);return PagedResult.of(taskId.equals("base")?List.of(result("b1",1,"Prior context","Prior reference A"),result("b2",2,"Current question","Reference")):List.of(result("c1",1,"Prior context","Prior reference B"),result("c2",2,"Current question","Reference")),0,200,2);});
        Map<String,Object> response=service.compatibility(7,"base",List.of("control"),"INTERSECTION");
        @SuppressWarnings("unchecked") List<Map<String,Object>> comparisons=(List<Map<String,Object>>)response.get("comparisons");
        assertEquals(0,comparisons.get(0).get("matchedSamples"));assertEquals(2,comparisons.get(0).get("changedSamples"));
        String migration=Files.readString(Path.of("src/main/resources/db/migration/V18__evaluation_comparisons.sql"));
        assertTrue(migration.contains("rag_evaluation_comparisons"));assertTrue(migration.contains("rag_evaluation_comparison_tasks"));assertTrue(migration.contains("ON DELETE RESTRICT"));
    }

    private TaskView task(String id){return new TaskView(id,id,"","dataset", "dataset",1,"dept",7,TaskStatus.COMPLETED,"AUTO",EvidenceProcessingMode.REVIEWED,ScoringMode.RULE_BASED,1,1,1,1,1,1,1,0,0,0,0,0,Instant.now(),Instant.now(),Instant.now(),Instant.now(),null);}
    private TurnResultView result(String id,int turn,String question,String reference){TurnSnapshot expected=new TurnSnapshot("turn",turn,question,true,reference,"ANSWER",null,List.of(),List.of(),List.<ReferenceFact>of(),null,List.<ExpectedSourceView>of());Map<String,Object> trace=new java.util.LinkedHashMap<>();trace.put("evaluationAggregation",Map.of("dimensions",List.of()));return new TurnResultView(id,"CASE-1","Case",turn,ExecutionStatus.SUCCESS,ScoreStatus.PASS,"actual","DOCUMENT","ANSWER","SUFFICIENT",List.of(),List.of(),List.of(),List.<RuleResult>of(),100.0,100L,10L,20L,30L,40L,2,"","",Instant.now(),Instant.now(),null,trace,expected);}
}
