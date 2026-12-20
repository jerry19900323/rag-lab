package com.example.raglab.api;

import com.example.raglab.application.AuthUser;
import com.example.raglab.application.EvaluationGenerationService;
import com.example.raglab.application.PagedResult;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Authenticated endpoints for AI-assisted evaluation-data generation. */
@RestController
@RequestMapping("/api/evaluation-generation")
public class EvaluationGenerationController {
    private final EvaluationGenerationService service;
    public EvaluationGenerationController(EvaluationGenerationService service){this.service=service;}

    @GetMapping("/capabilities") public Map<String,Object> capabilities(){return service.capabilities();}
    @PostMapping("/validate") public Map<String,Object> validate(@RequestBody EvaluationGenerationService.CreateRequest request,HttpServletRequest http){return service.validate(userId(http),request);}
    @PostMapping("/scope-preview") public Map<String,Object> scopePreview(@RequestBody EvaluationGenerationService.CreateRequest request,HttpServletRequest http){return service.scopePreview(userId(http),request);}
    @PostMapping("/tasks") public Map<String,Object> create(@RequestBody EvaluationGenerationService.CreateRequest request,HttpServletRequest http){return service.create(userId(http),request);}
    @GetMapping("/tasks") public PagedResult<Map<String,Object>> list(@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size,@RequestParam(required=false) String status,HttpServletRequest http){return service.list(userId(http),page,size,status);}
    @GetMapping("/tasks/{taskId}") public Map<String,Object> get(@PathVariable String taskId,HttpServletRequest http){return service.get(userId(http),taskId);}
    @GetMapping("/tasks/{taskId}/progress") public Map<String,Object> progress(@PathVariable String taskId,HttpServletRequest http){return service.progress(userId(http),taskId);}
    @GetMapping("/tasks/{taskId}/results") public PagedResult<Map<String,Object>> results(@PathVariable String taskId,@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size,HttpServletRequest http){return service.results(userId(http),taskId,page,size);}
    @GetMapping("/tasks/{taskId}/drafts") public PagedResult<Map<String,Object>> drafts(@PathVariable String taskId,@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size,HttpServletRequest http){return service.drafts(userId(http),taskId,page,size);}
    @PostMapping("/tasks/{taskId}/start") public Map<String,Object> start(@PathVariable String taskId,@RequestParam(defaultValue="false") boolean retryFailed,HttpServletRequest http){return service.start(userId(http),taskId,retryFailed);}
    @PostMapping("/tasks/{taskId}/cancel") public Map<String,Object> cancel(@PathVariable String taskId,HttpServletRequest http){return service.cancel(userId(http),taskId);}
    @PostMapping("/tasks/{taskId}/retry-failed") public Map<String,Object> retry(@PathVariable String taskId,HttpServletRequest http){return service.retryFailed(userId(http),taskId);}
    @PostMapping("/tasks/{taskId}/copy") public Map<String,Object> copy(@PathVariable String taskId,@RequestBody CopyRequest body,HttpServletRequest http){return service.copy(userId(http),taskId,body.name(),body.idempotencyKey(),body.seed(),body.regenerateSeed());}

    private long userId(HttpServletRequest request){AuthUser user=(AuthUser)request.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE);if(user==null)throw new IllegalStateException("Authenticated user is required");return user.userId();}
    public record CopyRequest(String name,String idempotencyKey,Integer seed,boolean regenerateSeed){public CopyRequest(String name,String idempotencyKey){this(name,idempotencyKey,null,false);}}
}
