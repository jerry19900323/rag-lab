package com.example.raglab.api;

import static com.example.raglab.application.EvaluationTaskDtos.*;

import com.example.raglab.application.EvaluationTaskService;
import com.example.raglab.application.PagedResult;
import com.example.raglab.application.AuthUser;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Authenticated API for evaluation task lifecycle, results and review records. */
@RestController
@RequestMapping("/api/evaluation-tasks")
public class EvaluationTaskController {
    private final EvaluationTaskService service;
    public EvaluationTaskController(EvaluationTaskService service) { this.service = service; }

    @GetMapping("/metadata") public TaskMetadata metadata() { return service.metadata(); }

    @PostMapping @ResponseStatus(HttpStatus.CREATED)
    public TaskView create(@RequestBody CreateTask request,HttpServletRequest http) { return service.create(userId(http),request); }

    @GetMapping
    public PagedResult<TaskView> list(@RequestParam(defaultValue="0") int page,
            @RequestParam(defaultValue="20") int size,@RequestParam(required=false) String query,
            @RequestParam(required=false) TaskStatus status,HttpServletRequest http) {
        return service.list(userId(http),page,size,query,status);
    }

    @GetMapping("/{taskId}") public TaskView get(@PathVariable String taskId,HttpServletRequest http) { return service.get(userId(http),taskId); }
    @GetMapping("/{taskId}/snapshot") public TaskSnapshot snapshot(@PathVariable String taskId,HttpServletRequest http) { return service.snapshot(userId(http),taskId); }
    @GetMapping("/{taskId}/progress") public TaskProgress progress(@PathVariable String taskId,HttpServletRequest http) { return service.progress(userId(http),taskId); }
    @GetMapping("/{taskId}/report") public TaskReport report(@PathVariable String taskId,HttpServletRequest http) { return service.report(userId(http),taskId); }

    @PostMapping("/{taskId}/start") public TaskView start(@PathVariable String taskId,HttpServletRequest http) { return service.start(userId(http),taskId); }
    @PostMapping("/{taskId}/cancel") public TaskView cancel(@PathVariable String taskId,HttpServletRequest http) { return service.cancel(userId(http),taskId); }
    @PostMapping("/{taskId}/rerun") @ResponseStatus(HttpStatus.CREATED)
    public TaskView rerun(@PathVariable String taskId,@RequestBody(required=false) RerunTask request,HttpServletRequest http) { return service.rerun(userId(http),taskId,request); }
    @DeleteMapping("/{taskId}") @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String taskId,HttpServletRequest http) { service.delete(userId(http),taskId); }

    @GetMapping("/{taskId}/results")
    public PagedResult<TurnResultView> results(@PathVariable String taskId,
            @RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size,
            @RequestParam(required=false) String caseCode,@RequestParam(required=false) String scoringStatus,
            @RequestParam(required=false) String executionStatus,HttpServletRequest http) {
        return service.caseResults(userId(http),taskId,page,size,caseCode,scoringStatus,executionStatus);
    }

    @GetMapping("/{taskId}/cases/{caseResultId}")
    public List<TurnResultView> caseDetail(@PathVariable String taskId,@PathVariable String caseResultId,HttpServletRequest http) {
        return service.caseDetail(userId(http),taskId,caseResultId);
    }
    @GetMapping("/{taskId}/results/{turnResultId}")
    public TurnResultView turnDetail(@PathVariable String taskId,@PathVariable String turnResultId,HttpServletRequest http) {
        return service.turnDetail(userId(http),taskId,turnResultId);
    }
    @GetMapping("/{taskId}/results/{turnResultId}/dimensions")
    public Object dimensions(@PathVariable String taskId,@PathVariable String turnResultId,HttpServletRequest http) {
        TurnResultView detail=service.turnDetail(userId(http),taskId,turnResultId);
        return detail.traceSummary().getOrDefault("evaluationAggregation",java.util.Map.of("status","NOT_APPLICABLE","dimensions",java.util.List.of()));
    }
    @PostMapping("/{taskId}/results/{turnResultId}/reviews")
    public ReviewRecord review(@PathVariable String taskId,@PathVariable String turnResultId,
            @RequestBody SubmitReview review,HttpServletRequest http) { return service.submitReview(userId(http),taskId,turnResultId,review); }
    @GetMapping("/{taskId}/results/{turnResultId}/reviews")
    public List<ReviewRecord> reviews(@PathVariable String taskId,@PathVariable String turnResultId,HttpServletRequest http) {
        return service.reviews(userId(http),taskId,turnResultId);
    }

    private long userId(HttpServletRequest request) {
        AuthUser user=(AuthUser)request.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE);
        if(user==null)throw new IllegalStateException("Authenticated user is required");
        return user.userId();
    }
}
