package com.example.raglab.api;

import com.example.raglab.application.AuthUser;
import com.example.raglab.application.EvaluationEngine;
import com.example.raglab.application.EvaluationPolicyService;
import com.example.raglab.application.EvaluationDatasetService;
import com.example.raglab.application.PagedResult;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Authenticated API for institution-scoped evaluation policies and evaluator capabilities. */
@RestController
@RequestMapping("/api/evaluation-policies")
public class EvaluationPolicyController {
    private final EvaluationPolicyService service;
    private final EvaluationEngine engine;
    private final EvaluationDatasetService datasets;
    public EvaluationPolicyController(EvaluationPolicyService service,EvaluationEngine engine,EvaluationDatasetService datasets){this.service=service;this.engine=engine;this.datasets=datasets;}

    @GetMapping public PagedResult<EvaluationPolicyService.PolicyView> list(@RequestParam(defaultValue="0") int page,
            @RequestParam(defaultValue="20") int size,@RequestParam(required=false) String query,
            @RequestParam(required=false) String status,HttpServletRequest request){return service.list(user(request),page,size,query,status);}
    @GetMapping("/{id}") public EvaluationPolicyService.PolicyView get(@PathVariable String id,HttpServletRequest request){return service.get(user(request),id);}
    @PostMapping @ResponseStatus(HttpStatus.CREATED) public EvaluationPolicyService.PolicyView create(@RequestBody EvaluationPolicyService.PolicyInput input,HttpServletRequest request){return service.create(user(request),input);}
    @PutMapping("/{id}") public EvaluationPolicyService.PolicyView update(@PathVariable String id,@RequestBody EvaluationPolicyService.PolicyInput input,HttpServletRequest request){return service.update(user(request),id,input);}
    @DeleteMapping("/{id}") @ResponseStatus(HttpStatus.NO_CONTENT) public void delete(@PathVariable String id,HttpServletRequest request){service.delete(user(request),id);}
    @PostMapping("/{id}/copy") @ResponseStatus(HttpStatus.CREATED) public EvaluationPolicyService.PolicyView copy(@PathVariable String id,@RequestBody CopyPolicy input,HttpServletRequest request){return service.copy(user(request),id,input.name());}
    @PostMapping("/{id}/status") public EvaluationPolicyService.PolicyView status(@PathVariable String id,@RequestBody PolicyStatus input,HttpServletRequest request){return service.setStatus(user(request),id,input.status(),input.expectedRevision());}
    @PostMapping("/{id}/validate") public EvaluationPolicyService.Validation validate(@PathVariable String id,HttpServletRequest request){return service.validate(user(request),id);}
    @GetMapping("/{id}/tasks") public List<Map<String,Object>> tasks(@PathVariable String id,HttpServletRequest request){return service.associatedTasks(user(request),id);}
    @GetMapping("/templates") public List<EvaluationPolicyService.Template> templates(){return service.templates();}
    @PostMapping("/from-template") @ResponseStatus(HttpStatus.CREATED) public EvaluationPolicyService.PolicyView fromTemplate(@RequestBody TemplateRequest input,HttpServletRequest request){return service.createFromTemplate(user(request),input.templateCode(),input.name());}
    @GetMapping("/capabilities/evaluators") public List<EvaluationEngine.EvaluatorDescriptor> evaluators(){return service.evaluators();}
    @GetMapping("/capabilities/dimensions") public List<EvaluationEngine.DimensionDescriptor> dimensions(){return service.dimensions();}
    @GetMapping("/capabilities/models") public Map<String,Object> modelCapabilities(){return Map.of("EVALUATION_JUDGE",service.modelAvailability(com.example.raglab.application.ModelPurpose.EVALUATION_JUDGE),"EVALUATION_GENERATION",service.modelAvailability(com.example.raglab.application.ModelPurpose.EVALUATION_GENERATION));}
    @GetMapping("/compatibility") public EvaluationPolicyService.Validation compatibility(@RequestParam String policyId,@RequestParam String datasetId,HttpServletRequest request){return service.compatibility(user(request),policyId,datasetId,datasets);}
    @GetMapping("/task-snapshot/{taskId}") public Map<String,Object> taskSnapshot(@PathVariable String taskId,HttpServletRequest request){return service.taskSnapshot(user(request),taskId);}
    private long user(HttpServletRequest request){AuthUser user=(AuthUser)request.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE);if(user==null||!user.isActive())throw new IllegalStateException("Authenticated user is required");return user.userId();}
    public record CopyPolicy(String name){} public record PolicyStatus(String status,Long expectedRevision){} public record TemplateRequest(String templateCode,String name){}
}
