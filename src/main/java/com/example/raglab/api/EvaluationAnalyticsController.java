package com.example.raglab.api;

import com.example.raglab.application.AuthUser;
import com.example.raglab.application.EvaluationAnalyticsService;
import com.example.raglab.application.PagedResult;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Authenticated advanced reporting, comparison, and export endpoints. */
@RestController
@RequestMapping("/api/evaluation-analytics")
public class EvaluationAnalyticsController {
    private static final MediaType XLSX=MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
    private final EvaluationAnalyticsService service;
    public EvaluationAnalyticsController(EvaluationAnalyticsService service){this.service=service;}

    @GetMapping("/tasks/{taskId}/report") public Map<String,Object> report(@PathVariable String taskId,HttpServletRequest request){return service.advancedReport(userId(request),taskId);}
    @GetMapping("/tasks/{taskId}/dimensions") public Map<String,Object> dimensions(@PathVariable String taskId,HttpServletRequest request){return Map.of("taskId",taskId,"dimensions",service.advancedReport(userId(request),taskId).get("dimensionMetrics"));}
    @GetMapping("/tasks/{taskId}/groups") public Map<String,Object> groups(@PathVariable String taskId,HttpServletRequest request){return Map.of("taskId",taskId,"groups",service.advancedReport(userId(request),taskId).get("groups"));}
    @GetMapping("/tasks/{taskId}/failures") public Map<String,Object> failures(@PathVariable String taskId,HttpServletRequest request){return Map.of("taskId",taskId,"items",service.advancedReport(userId(request),taskId).get("failureAttributions"));}
    @GetMapping("/tasks/{taskId}/performance") public Map<String,Object> performance(@PathVariable String taskId,HttpServletRequest request){Map<String,Object> report=service.advancedReport(userId(request),taskId);return Map.of("taskId",taskId,"requestPerformance",report.get("requestPerformance"),"stagePerformance",report.get("stagePerformance"));}
    @GetMapping("/tasks/{taskId}/tokens") public Map<String,Object> tokens(@PathVariable String taskId,HttpServletRequest request){Map<String,Object> report=service.advancedReport(userId(request),taskId);com.example.raglab.application.EvaluationTaskDtos.TaskReport base=(com.example.raglab.application.EvaluationTaskDtos.TaskReport)report.get("baseReport");return Map.of("taskId",taskId,"modelUsage",report.get("modelUsage"),"metrics",base.metrics());}
    @GetMapping("/tasks/{taskId}/retrieval") public Map<String,Object> retrieval(@PathVariable String taskId,HttpServletRequest request){Map<String,Object> report=service.advancedReport(userId(request),taskId);return Map.of("taskId",taskId,"retrieval",report.get("retrieval"));}
    @GetMapping("/tasks/{taskId}/behavior") public Map<String,Object> behavior(@PathVariable String taskId,HttpServletRequest request){Map<String,Object> report=service.advancedReport(userId(request),taskId);return Map.of("taskId",taskId,"behaviorConfusion",report.get("behaviorConfusion"));}
    @GetMapping("/tasks/{taskId}/export") public ResponseEntity<byte[]> exportTask(@PathVariable String taskId,@RequestParam(defaultValue="json") String format,HttpServletRequest request){byte[] data=service.exportTask(userId(request),taskId,format);return attachment("evaluation-"+taskId+"."+format,format,data);}
    @GetMapping("/comparability") public Map<String,Object> comparability(@RequestParam String baselineTaskId,@RequestParam List<String> controlTaskIds,@RequestParam(defaultValue="STRICT") String mode,HttpServletRequest request){return service.compatibility(userId(request),baselineTaskId,controlTaskIds,mode);}
    @PostMapping("/comparisons") public Map<String,Object> create(@RequestBody EvaluationAnalyticsService.CreateComparison input,HttpServletRequest request){return service.createComparison(userId(request),input);}
    @GetMapping("/comparisons") public Map<String,Object> list(@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size,HttpServletRequest request){return service.listComparisons(userId(request),page,size);}
    @GetMapping("/comparisons/{comparisonId}") public Map<String,Object> get(@PathVariable String comparisonId,HttpServletRequest request){return service.comparison(userId(request),comparisonId);}
    @GetMapping("/comparisons/{comparisonId}/differences") public Map<String,Object> differences(@PathVariable String comparisonId,@RequestParam(required=false) String caseCode,@RequestParam(required=false) String status,@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size,HttpServletRequest request){return service.differences(userId(request),comparisonId,caseCode,status,page,size);}
    @GetMapping("/comparisons/{comparisonId}/configuration") public Map<String,Object> config(@PathVariable String comparisonId,HttpServletRequest request){return service.configurationDifferences(userId(request),comparisonId);}
    @GetMapping("/comparisons/{comparisonId}/export") public ResponseEntity<byte[]> exportComparison(@PathVariable String comparisonId,@RequestParam(defaultValue="json") String format,HttpServletRequest request){byte[] data=service.exportComparison(userId(request),comparisonId,format);return attachment("comparison-"+comparisonId+"."+format,format,data);}
    @DeleteMapping("/comparisons/{comparisonId}") public void delete(@PathVariable String comparisonId,HttpServletRequest request){service.deleteComparison(userId(request),comparisonId);}
    private ResponseEntity<byte[]> attachment(String filename,String format,byte[] body){MediaType type="xlsx".equalsIgnoreCase(format)?XLSX:MediaType.APPLICATION_JSON;return ResponseEntity.ok().contentType(type).header(HttpHeaders.CONTENT_DISPOSITION,ContentDisposition.attachment().filename(filename).build().toString()).body(body);}
    private long userId(HttpServletRequest request){AuthUser user=(AuthUser)request.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE);if(user==null)throw new IllegalStateException("Authenticated user is required");return user.userId();}
}
