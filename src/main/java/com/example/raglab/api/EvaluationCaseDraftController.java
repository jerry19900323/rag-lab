package com.example.raglab.api;

import com.example.raglab.application.AuthUser;
import com.example.raglab.application.EvaluationCaseDraftService;
import com.example.raglab.application.PagedResult;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.time.Instant;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Exposes authenticated case-draft creation, review, and provenance workflows. */
@RestController
@RequestMapping("/api/evaluation-case-drafts")
public class EvaluationCaseDraftController {
    private final EvaluationCaseDraftService service;
    public EvaluationCaseDraftController(EvaluationCaseDraftService service) { this.service = service; }

    @GetMapping("/history/{conversationId}/eligibility")
    public Map<String,Object> eligibility(@PathVariable String conversationId,HttpServletRequest request){return service.historyEligibility(userId(request),conversationId);}
    @PostMapping("/history/preview")
    public Map<String,Object> preview(@RequestBody EvaluationCaseDraftService.HistoryRequest input,HttpServletRequest request){return service.previewHistory(userId(request),input);}
    @PostMapping("/duplicates/check")
    public Map<String,Object> duplicateCheck(@RequestBody EvaluationCaseDraftService.DuplicateCheckRequest input,HttpServletRequest request){return service.checkDuplicate(userId(request),input);}
    @PostMapping("/sources/validate")
    public Map<String,Object> validateSources(@RequestBody EvaluationCaseDraftService.SourceValidationRequest input,HttpServletRequest request){return service.validateSources(userId(request),input);}
    @PostMapping("/sources/preview")
    public Map<String,Object> previewSources(@RequestBody EvaluationCaseDraftService.SourcePreviewRequest input,HttpServletRequest request){return service.previewSources(userId(request),input);}
    @PostMapping("/history")
    public Map<String,Object> fromHistory(@RequestBody EvaluationCaseDraftService.CreateHistoryDraft input,HttpServletRequest request){return service.createHistoryDraft(userId(request),input);}
    @PostMapping
    public Map<String,Object> createAuthored(@RequestBody EvaluationCaseDraftService.AuthoredDraftRequest input,HttpServletRequest request){return service.createAuthoredDraft(userId(request),input);}
    @PostMapping("/evaluation-results")
    public Map<String,Object> fromEvaluationResult(@RequestBody EvaluationCaseDraftService.EvaluationResultRequest input,HttpServletRequest request){return service.createEvaluationResultDraft(userId(request),input);}
    @GetMapping
    public PagedResult<Map<String,Object>> list(@RequestParam String datasetId,@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size,@RequestParam(required=false) String status,@RequestParam(required=false) String originType,HttpServletRequest request){return service.list(userId(request),datasetId,page,size,status,originType);}
    @GetMapping("/search")
    public PagedResult<Map<String,Object>> search(@RequestParam(required=false) String datasetId,
            @RequestParam(required=false) List<String> datasetIds,
            @RequestParam(required=false) String status,
            @RequestParam(required=false) String reviewStatus,
            @RequestParam(required=false) String originType,
            @RequestParam(required=false) Long createdBy,
            @RequestParam(required=false) String keyword,
            @RequestParam(required=false) @DateTimeFormat(iso=DateTimeFormat.ISO.DATE_TIME) Instant createdFrom,
            @RequestParam(required=false) @DateTimeFormat(iso=DateTimeFormat.ISO.DATE_TIME) Instant createdTo,
            @RequestParam(required=false) @DateTimeFormat(iso=DateTimeFormat.ISO.DATE_TIME) Instant updatedFrom,
            @RequestParam(required=false) @DateTimeFormat(iso=DateTimeFormat.ISO.DATE_TIME) Instant updatedTo,
            @RequestParam(defaultValue="updatedAt") String sort,
            @RequestParam(defaultValue="DESC") String direction,
            @RequestParam(defaultValue="0") int page,
            @RequestParam(defaultValue="20") int size,
            HttpServletRequest request) {
        return service.search(userId(request), new EvaluationCaseDraftService.DraftSearchFilter(datasetId,datasetIds,
                status,reviewStatus,originType,createdBy,keyword,createdFrom,createdTo,updatedFrom,updatedTo,sort,direction),page,size);
    }
    @GetMapping("/{draftId}")
    public Map<String,Object> get(@PathVariable String draftId,HttpServletRequest request){return service.get(userId(request),draftId);}
    @PutMapping("/{draftId}")
    public Map<String,Object> update(@PathVariable String draftId,@RequestParam long expectedRevision,@RequestParam(required=false) Boolean shareOriginContent,@RequestBody com.example.raglab.application.EvaluationDatasetDtos.CaseInput input,HttpServletRequest request){return service.update(userId(request),draftId,expectedRevision,input,shareOriginContent);}
    @DeleteMapping("/{draftId}")
    public void delete(@PathVariable String draftId,@RequestParam long expectedRevision,HttpServletRequest request){service.delete(userId(request),draftId,expectedRevision);}
    @PostMapping("/{draftId}/submit")
    public Map<String,Object> submit(@PathVariable String draftId,@RequestParam long expectedRevision,HttpServletRequest request){return service.submit(userId(request),draftId,expectedRevision);}
    @PostMapping("/batch/submit")
    public List<Map<String,Object>> batchSubmit(@RequestBody List<EvaluationCaseDraftService.DraftRevision> input,HttpServletRequest request){return service.batchSubmit(userId(request),input);}
    @PostMapping("/{draftId}/review")
    public Map<String,Object> review(@PathVariable String draftId,@RequestParam long expectedRevision,@RequestBody EvaluationCaseDraftService.ReviewInput input,HttpServletRequest request){return service.review(userId(request),draftId,expectedRevision,input);}
    @PostMapping("/batch/review")
    public List<Map<String,Object>> batchReview(@RequestBody BatchReviewRequest input,HttpServletRequest request){return service.batchReview(userId(request),input.items());}
    @PostMapping("/{draftId}/publish")
    public Map<String,Object> publish(@PathVariable String draftId,@RequestBody PublishRequest input,HttpServletRequest request){return service.publish(userId(request),draftId,input.expectedDraftRevision(),input.expectedDatasetRevision(),input.confirmSharedPublication());}
    @PostMapping("/batch/publish")
    public List<Map<String,Object>> batchPublish(@RequestBody BatchPublishRequest input,HttpServletRequest request){return service.batchPublish(userId(request),input.items(),input.confirmSharedPublication());}
    @PostMapping("/batch/publish/v2")
    public EvaluationCaseDraftService.BatchPublishResult batchPublishRevisioned(@RequestBody RevisionedBatchPublishRequest input,HttpServletRequest request){return service.batchPublishRevisioned(userId(request),input.items(),input.expectedDatasetRevisions(),input.confirmSharedPublication());}
    @GetMapping("/{draftId}/reviews")
    public List<Map<String,Object>> reviews(@PathVariable String draftId,HttpServletRequest request){return service.reviews(userId(request),draftId);}
    @GetMapping("/published-cases/{caseId}/source")
    public Map<String,Object> source(@PathVariable String caseId,HttpServletRequest request){return service.publishedSource(userId(request),caseId);}

    private long userId(HttpServletRequest request){AuthUser user=(AuthUser)request.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE);if(user==null)throw new IllegalStateException("Authenticated user is required");return user.userId();}
    public record BatchReviewRequest(List<EvaluationCaseDraftService.BatchReviewItem> items){}
    public record BatchPublishRequest(List<EvaluationCaseDraftService.PublishItem> items,boolean confirmSharedPublication){}
    public record RevisionedBatchPublishRequest(List<EvaluationCaseDraftService.RevisionedPublishItem> items,Map<String,Long> expectedDatasetRevisions,boolean confirmSharedPublication){}
    public record PublishRequest(long expectedDraftRevision,long expectedDatasetRevision,boolean confirmSharedPublication){}
}
