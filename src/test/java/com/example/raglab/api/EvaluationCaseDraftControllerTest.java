package com.example.raglab.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.raglab.application.AuthUser;
import com.example.raglab.application.EvaluationCaseDraftService;
import com.example.raglab.application.EvaluationDatasetDtos.CaseInput;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EvaluationCaseDraftControllerTest {
    private final EvaluationCaseDraftService service = mock(EvaluationCaseDraftService.class);
    private final EvaluationCaseDraftController controller = new EvaluationCaseDraftController(service);
    private final HttpServletRequest request = mock(HttpServletRequest.class);

    @Test void updatePreservesOmittedShareFlagInsteadOfCoercingItToFalse() {
        when(request.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE))
                .thenReturn(new AuthUser(7, "user", "hash", "User", "ACTIVE", "USER"));
        CaseInput input = new CaseInput("C-1", "Case", "", null, java.util.List.of(), false, 0,
                java.util.List.of(), 1L);

        controller.update("draft-1", 1, null, input, request);

        verify(service).update(eq(7L), eq("draft-1"), eq(1L), eq(input), eq((Boolean) null));
    }

    @Test void updateForwardsExplicitFalseAndDetailReturnsPersistedFlag() {
        when(request.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE))
                .thenReturn(new AuthUser(7, "user", "hash", "User", "ACTIVE", "USER"));
        CaseInput input = new CaseInput("C-1", "Case", "", null, java.util.List.of(), false, 0,
                java.util.List.of(), 1L);
        when(service.get(7, "draft-1")).thenReturn(Map.of("draftId", "draft-1", "shareOriginContent", true));

        controller.update("draft-1", 2, false, input, request);
        Map<String, Object> detail = controller.get("draft-1", request);

        verify(service).update(eq(7L), eq("draft-1"), eq(2L), eq(input), eq(Boolean.FALSE));
        assertEquals(true, detail.get("shareOriginContent"));
    }

    @Test void revisionedBatchPublishForwardsInitialDatasetRevisionMap() {
        when(request.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE))
                .thenReturn(new AuthUser(7, "user", "hash", "User", "ACTIVE", "USER"));
        Map<String, Long> revisions = Map.of("dataset-1", 8L);
        var items = java.util.List.of(new EvaluationCaseDraftService.RevisionedPublishItem("draft-1", 3L));
        var response = new EvaluationCaseDraftService.BatchPublishResult(java.util.List.of(Map.of("idempotent", false)),
                Map.of("dataset-1", 9L));
        when(service.batchPublishRevisioned(7L, items, revisions, true)).thenReturn(response);

        var actual = controller.batchPublishRevisioned(
                new EvaluationCaseDraftController.RevisionedBatchPublishRequest(items, revisions, true), request);

        verify(service).batchPublishRevisioned(7L, items, revisions, true);
        assertEquals(Map.of("dataset-1", 9L), actual.finalDatasetRevisions());
    }
}
