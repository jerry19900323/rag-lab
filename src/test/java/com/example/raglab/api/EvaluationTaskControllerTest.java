package com.example.raglab.api;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.example.raglab.application.AuthUser;
import com.example.raglab.application.EvaluationTaskDtos.*;
import com.example.raglab.application.EvaluationTaskService;
import com.example.raglab.application.EvidenceProcessingMode;
import com.example.raglab.application.PagedResult;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(EvaluationTaskController.class)
@Import(ApiExceptionHandler.class)
class EvaluationTaskControllerTest {
    @Autowired private MockMvc mvc;
    @MockitoBean private EvaluationTaskService service;

    @Test void publishesEnumsAndResourceLimits(){
        when(service.metadata()).thenReturn(new TaskMetadata(List.of("CREATED","QUEUED","RUNNING"),
                List.of("AUTO","DOCUMENT"),List.of("DIRECT","REVIEWED"),List.of("RULE_BASED"),1,2,2,200));
        try{mvc.perform(get("/api/evaluation-tasks/metadata")).andExpect(status().isOk())
                .andExpect(jsonPath("$.defaultConcurrency").value(1)).andExpect(jsonPath("$.maxConcurrency").value(2))
                .andExpect(jsonPath("$.maxConcurrentCases").value(2));}
        catch(Exception ex){throw new AssertionError(ex);}
    }

    @Test void createsTaskUsingAuthenticatedIdentityWithoutReferenceDataInChatRequest() throws Exception {
        when(service.create(eq(41L),any(CreateTask.class))).thenReturn(task());
        mvc.perform(post("/api/evaluation-tasks").requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE,user())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"taskName\":\"Smoke\",\"datasetId\":\"dataset-1\",\"caseIds\":[\"case-1\"],\"questionMode\":\"AUTO\",\"evidenceProcessingMode\":\"REVIEWED\"}"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("CREATED"))
                .andExpect(jsonPath("$.totalScoredTurns").value(1));
        verify(service).create(eq(41L),any(CreateTask.class));
    }

    @Test void delegatesPaginatedTaskList(){
        when(service.list(41L,0,20,"smoke",TaskStatus.QUEUED)).thenReturn(PagedResult.of(List.of(task()),0,20,1));
        try{mvc.perform(get("/api/evaluation-tasks").requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE,user())
                        .param("query","smoke").param("status","QUEUED"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1));}
        catch(Exception ex){throw new AssertionError(ex);}
    }

    @Test void idempotentStartAndCancelUseServiceLifecycle() throws Exception {
        when(service.start(41L,"task-1")).thenReturn(task());
        when(service.cancel(41L,"task-1")).thenReturn(task());
        mvc.perform(post("/api/evaluation-tasks/task-1/start").requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE,user()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value("task-1"));
        mvc.perform(post("/api/evaluation-tasks/task-1/cancel").requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE,user()))
                .andExpect(status().isOk());
        verify(service).start(41L,"task-1");verify(service).cancel(41L,"task-1");
    }

    @Test void exposesProgressReportAndImmutableSnapshotRoutes() throws Exception {
        when(service.progress(41L,"task-1")).thenReturn(new TaskProgress("task-1",TaskStatus.RUNNING,1,2,0,1,0,0,0,0,0,0,Instant.EPOCH));
        when(service.report(41L,"task-1")).thenReturn(new TaskReport("task-1",TaskStatus.RUNNING,1,2,1,0,4L,
                Map.of("rulePassRate",new Metric(null,0,0,"NOT_APPLICABLE")),Map.of(),Map.of(),null,Instant.EPOCH));
        when(service.snapshot(41L,"task-1")).thenReturn(new TaskSnapshot("1","NOT_REQUIRED",List.of(),"AUTO","REVIEWED","RULE_BASED","RULE_BASED_V1",List.of()));
        mvc.perform(get("/api/evaluation-tasks/task-1/progress").requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE,user()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.completedTurns").value(1));
        mvc.perform(get("/api/evaluation-tasks/task-1/report").requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE,user()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.metrics.rulePassRate.status").value("NOT_APPLICABLE"));
        mvc.perform(get("/api/evaluation-tasks/task-1/snapshot").requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE,user()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.schemaVersion").value("1"));
    }

    @Test void rejectsMissingAuthenticatedIdentity() throws Exception {
        org.junit.jupiter.api.Assertions.assertThrows(jakarta.servlet.ServletException.class,
                ()->mvc.perform(get("/api/evaluation-tasks")));
    }

    private AuthUser user(){return new AuthUser(41,"user","hash","User","ACTIVE","USER","dept-a","INTERNAL");}
    private TaskView task(){return new TaskView("task-1","Smoke","","dataset-1","Data",3,"dept-a",41,
            TaskStatus.CREATED,"AUTO",EvidenceProcessingMode.REVIEWED,ScoringMode.RULE_BASED,1,1,2,1,0,0,
            0,0,0,0,0,0,null,null,Instant.EPOCH,Instant.EPOCH,null);}
}
