package com.example.raglab.api;

import com.example.raglab.application.AuthUser;
import com.example.raglab.application.EvaluationReviewQueueService;
import com.example.raglab.application.EvaluationReviewQueueService.ReviewQueueFilter;
import com.example.raglab.application.PagedResult;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.Map;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Exposes a permission-scoped queue over existing evaluation review records. */
@RestController
@RequestMapping("/api/evaluation-reviews")
public class EvaluationReviewQueueController {
    private final EvaluationReviewQueueService service;

    public EvaluationReviewQueueController(EvaluationReviewQueueService service) {
        this.service = service;
    }

    @GetMapping
    public PagedResult<Map<String, Object>> list(
            @RequestParam(required = false) String datasetId,
            @RequestParam(required = false) String taskId,
            @RequestParam(required = false) String policyId,
            @RequestParam(defaultValue = "PENDING") String reviewStatus,
            @RequestParam(required = false) String reviewReason,
            @RequestParam(required = false) String evaluatorCode,
            @RequestParam(required = false) String dimensionCode,
            @RequestParam(required = false) String caseCode,
            @RequestParam(required = false) String questionKeyword,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "createdAt") String sort,
            HttpServletRequest request) {
        return service.list(userId(request), new ReviewQueueFilter(datasetId, taskId, policyId,
                reviewStatus, reviewReason, evaluatorCode, dimensionCode, caseCode,
                questionKeyword, from, to), page, size, sort);
    }

    @GetMapping("/stats")
    public Map<String, Long> stats(
            @RequestParam(required = false) String datasetId,
            @RequestParam(required = false) String taskId,
            @RequestParam(required = false) String policyId,
            @RequestParam(required = false) String reviewStatus,
            @RequestParam(required = false) String reviewReason,
            @RequestParam(required = false) String evaluatorCode,
            @RequestParam(required = false) String dimensionCode,
            @RequestParam(required = false) String caseCode,
            @RequestParam(required = false) String questionKeyword,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            HttpServletRequest request) {
        return service.stats(userId(request), new ReviewQueueFilter(datasetId, taskId, policyId,
                reviewStatus, reviewReason, evaluatorCode, dimensionCode, caseCode,
                questionKeyword, from, to));
    }

    private long userId(HttpServletRequest request) {
        AuthUser user = (AuthUser) request.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE);
        if (user == null) throw new IllegalStateException("Authenticated user is required");
        return user.userId();
    }
}
