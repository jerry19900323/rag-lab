package com.example.raglab.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.raglab.application.AccessPolicyService;
import com.example.raglab.application.AuthUser;
import com.example.raglab.application.DocumentIndexJobService;
import com.example.raglab.application.DocumentIndexingService;
import com.example.raglab.application.DocumentProcessingResult;
import com.example.raglab.application.DocumentSummary;
import com.example.raglab.application.DocumentNotFoundException;
import com.example.raglab.application.KnowledgeBaseService;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import java.util.List;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(DocumentIndexJobController.class)
@Import(ApiExceptionHandler.class)
class DocumentIndexJobControllerTest {
    @Autowired private MockMvc mvc;
    @MockitoBean private DocumentIndexingService indexing;
    @MockitoBean private DocumentIndexJobService jobs;
    @MockitoBean private KnowledgeBaseService bases;
    @MockitoBean private AccessPolicyService access;

    @Test
    void returnsAcceptedJobBeforeIndexingCompletes() throws Exception {
        String baseId = KnowledgeBaseService.DEFAULT_ID;
        var upload = new DocumentIndexingService.PreparedUpload(
                new DocumentProcessingResult("notes.txt", "TEXT", 4, 0, 800, 100, List.of()),
                "hash", "text/plain");
        var queued = new DocumentIndexJobService.JobView("11111111-1111-4111-8111-111111111111",
                "QUEUED", "doc-1", null, baseId, null, "2026-12-10T00:00:00Z", null, null);
        when(bases.require(null)).thenReturn(baseId);
        when(indexing.allocateDocumentId(null)).thenReturn("doc-1");
        when(indexing.prepareUpload(any(), eq(800), eq(100))).thenReturn(upload);
        when(jobs.submit(eq(upload), eq("doc-1"), eq(baseId), eq(7L), nullable(String.class)))
                .thenReturn(queued);

        mvc.perform(multipart("/api/documents/index/async")
                        .file(new MockMultipartFile("file", "notes.txt", "text/plain", "text".getBytes()))
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isAccepted())
                .andExpect(header().string("Location", "/api/documents/index-jobs/" + queued.jobId()))
                .andExpect(jsonPath("$.status").value("QUEUED"))
                .andExpect(jsonPath("$.documentId").value("doc-1"));
        verify(access).requireMaintainBase(7, baseId);
    }

    @Test
    void pollsJobAsAuthenticatedOwner() throws Exception {
        String jobId = "11111111-1111-4111-8111-111111111111";
        when(jobs.get(jobId, 7, false)).thenReturn(new DocumentIndexJobService.JobView(jobId,
                "SUCCEEDED", "document-1", "ingestion-1", KnowledgeBaseService.DEFAULT_ID,
                null, "start", "running", "finished"));
        mvc.perform(get("/api/documents/index-jobs/" + jobId)
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.documentId").value("document-1"));
    }

    @Test
    void replacesOnlyTheSelectedExistingDocument() throws Exception {
        String baseId = KnowledgeBaseService.DEFAULT_ID;
        var upload = new DocumentIndexingService.PreparedUpload(
                new DocumentProcessingResult("updated.txt", "TEXT", 4, 0, 800, 100, List.of()),
                "hash", "text/plain");
        var queued = new DocumentIndexJobService.JobView("11111111-1111-4111-8111-111111111111",
                "QUEUED", "doc-1", "ing-2", baseId, null, "now", null, null);
        when(indexing.allocateDocumentId("doc-1")).thenReturn("doc-1");
        when(access.requireMaintainDocument(7, "doc-1")).thenReturn(new DocumentSummary(
                "doc-1", "original.txt", "TEXT", "old", 4, 1,
                "ing-1", "COMPLETED", Instant.EPOCH, Instant.EPOCH,
                null, null, null, baseId));
        when(indexing.prepareUpload(any(), eq(800), eq(100))).thenReturn(upload);
        when(jobs.submitReplacement(eq(upload), eq("doc-1"), eq(baseId), eq(7L), nullable(String.class)))
                .thenReturn(queued);

        mvc.perform(multipart("/api/documents/doc-1/index/async")
                        .file(new MockMultipartFile("file", "updated.txt", "text/plain", "text".getBytes()))
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.documentId").value("doc-1"));
        verify(access).requireMaintainDocument(7, "doc-1");
    }

    @Test
    void doesNotCreateADocumentWhenSelectedReplacementWasDeleted() throws Exception {
        when(indexing.allocateDocumentId("missing")).thenReturn("missing");
        when(access.requireMaintainDocument(7, "missing"))
                .thenThrow(new DocumentNotFoundException("missing"));

        mvc.perform(multipart("/api/documents/missing/index/async")
                        .file(new MockMultipartFile("file", "updated.txt", "text/plain", "text".getBytes()))
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isNotFound());
    }

    private AuthUser user() {
        return new AuthUser(7, "user", "hash", "User", "ACTIVE", "USER");
    }
}
