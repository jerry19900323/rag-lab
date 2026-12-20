package com.example.raglab.api;

import static com.example.raglab.application.EvaluationDatasetDtos.*;

import com.example.raglab.application.AuthUser;
import com.example.raglab.application.EvaluationDatasetService;
import com.example.raglab.application.PagedResult;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** Exposes authenticated evaluation dataset management endpoints. */
@RestController
@RequestMapping("/api/evaluation-datasets")
public class EvaluationDatasetController {
    private static final MediaType XLSX = MediaType.parseMediaType(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
    private final EvaluationDatasetService service;

    public EvaluationDatasetController(EvaluationDatasetService service) { this.service = service; }

    @GetMapping("/metadata")
    public Metadata metadata() { return service.metadata(); }

    @PostMapping
    public DatasetView create(@RequestBody DatasetInput input, HttpServletRequest request) {
        return service.create(userId(request), input);
    }

    @GetMapping
    public PagedResult<DatasetView> list(@RequestParam(defaultValue="0") int page,
            @RequestParam(defaultValue="20") int size, @RequestParam(required=false) String query,
            @RequestParam(required=false) DatasetStatus status,
            @RequestParam(required=false) String knowledgeBaseId,
            @RequestParam(required=false) Long createdBy,
            @RequestParam(defaultValue="updatedAt") String sort, HttpServletRequest request) {
        return service.list(userId(request), page, size, query, status, knowledgeBaseId, createdBy, sort);
    }

    @GetMapping("/{datasetId}")
    public DatasetView get(@PathVariable String datasetId, HttpServletRequest request) {
        return service.get(userId(request), datasetId);
    }

    @PutMapping("/{datasetId}")
    public DatasetView update(@PathVariable String datasetId, @RequestBody DatasetInput input,
            HttpServletRequest request) { return service.update(userId(request), datasetId, input); }

    @DeleteMapping("/{datasetId}")
    public void delete(@PathVariable String datasetId, @RequestParam long expectedRevision,
            HttpServletRequest request) {
        service.delete(userId(request), datasetId, expectedRevision);
    }

    @PostMapping("/{datasetId}/activate")
    public DatasetView activate(@PathVariable String datasetId, @RequestBody RevisionRequest body,
            HttpServletRequest request) {
        return service.setStatus(userId(request), datasetId, DatasetStatus.ACTIVE, body.expectedRevision());
    }

    @PostMapping("/{datasetId}/archive")
    public DatasetView archive(@PathVariable String datasetId, @RequestBody RevisionRequest body,
            HttpServletRequest request) {
        return service.setStatus(userId(request), datasetId, DatasetStatus.ARCHIVED, body.expectedRevision());
    }

    @PostMapping("/{datasetId}/restore")
    public DatasetView restore(@PathVariable String datasetId, @RequestBody RevisionRequest body,
            HttpServletRequest request) {
        return service.setStatus(userId(request), datasetId, DatasetStatus.DRAFT, body.expectedRevision());
    }

    @PostMapping("/{datasetId}/copy")
    public DatasetView copy(@PathVariable String datasetId, @RequestBody CopyDatasetRequest body,
            HttpServletRequest request) { return service.copy(userId(request), datasetId, body.name()); }

    @GetMapping("/{datasetId}/stats")
    public DatasetStats stats(@PathVariable String datasetId, HttpServletRequest request) {
        return service.stats(userId(request), datasetId);
    }

    @GetMapping("/{datasetId}/cases")
    public PagedResult<CaseSummary> cases(@PathVariable String datasetId,
            @RequestParam(defaultValue="0") int page, @RequestParam(defaultValue="20") int size,
            @RequestParam(required=false) String caseCode, @RequestParam(required=false) String query,
            @RequestParam(required=false) Difficulty difficulty, @RequestParam(required=false) String tag,
            @RequestParam(required=false) Boolean enabled, @RequestParam(required=false) Boolean multiTurn,
            @RequestParam(required=false) ExpectedAnswerBehavior behavior,
            @RequestParam(defaultValue="sortOrder") String sort, HttpServletRequest request) {
        return service.listCases(userId(request), datasetId, page, size, caseCode, query,
                difficulty, tag, enabled, multiTurn, behavior, sort);
    }

    @PostMapping("/{datasetId}/cases")
    public CaseView createCase(@PathVariable String datasetId, @RequestBody CaseInput input,
            HttpServletRequest request) { return service.saveCase(userId(request), datasetId, null, input); }

    @GetMapping("/{datasetId}/cases/{caseId}")
    public CaseView getCase(@PathVariable String datasetId, @PathVariable String caseId,
            HttpServletRequest request) { return service.getCase(userId(request), datasetId, caseId); }

    @PutMapping("/{datasetId}/cases/{caseId}")
    public CaseView updateCase(@PathVariable String datasetId, @PathVariable String caseId,
            @RequestBody CaseInput input, HttpServletRequest request) {
        return service.saveCase(userId(request), datasetId, caseId, input);
    }

    @DeleteMapping("/{datasetId}/cases/{caseId}")
    public void deleteCase(@PathVariable String datasetId, @PathVariable String caseId,
            @RequestParam long expectedRevision, HttpServletRequest request) {
        service.deleteCase(userId(request), datasetId, caseId, expectedRevision);
    }

    @PostMapping("/{datasetId}/cases/{caseId}/copy")
    public CaseView copyCase(@PathVariable String datasetId, @PathVariable String caseId,
            @RequestBody CopyCaseRequest body, HttpServletRequest request) {
        return service.copyCase(userId(request), datasetId, caseId, body.caseCode(), body.name(), body.expectedRevision());
    }

    @PostMapping("/{datasetId}/cases/batch")
    public void batchCases(@PathVariable String datasetId, @RequestParam String action,
            @RequestBody BatchCaseAction body, HttpServletRequest request) {
        if (!"ENABLE".equals(action) && !"DISABLE".equals(action) && !"DELETE".equals(action))
            throw new IllegalArgumentException("action must be ENABLE, DISABLE, or DELETE");
        boolean deleting="DELETE".equals(action);
        Boolean enabled="ENABLE".equals(action)?true:"DISABLE".equals(action)?false:body.enabled();
        service.batchCases(userId(request), datasetId,
                new BatchCaseAction(body.caseIds(), enabled, body.expectedRevision()), deleting);
    }

    @PostMapping("/{datasetId}/cases/reorder")
    public void reorder(@PathVariable String datasetId, @RequestBody ReorderCases body,
            HttpServletRequest request) { service.reorderCases(userId(request), datasetId, body); }

    @GetMapping("/{datasetId}/tags")
    public java.util.List<String> tags(@PathVariable String datasetId, HttpServletRequest request) {
        return service.tags(userId(request), datasetId);
    }

    @GetMapping("/{datasetId}/export")
    public ResponseEntity<?> export(@PathVariable String datasetId,
            @RequestParam(defaultValue="json") String format, HttpServletRequest request) {
        if ("json".equalsIgnoreCase(format)) return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON).body(service.exportDataset(userId(request), datasetId));
        if ("xlsx".equalsIgnoreCase(format)) return ResponseEntity.ok().contentType(XLSX)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename("evaluation-dataset-"+datasetId+".xlsx").build().toString())
                .body(service.exportWorkbook(userId(request), datasetId));
        throw new IllegalArgumentException("format must be json or xlsx");
    }

    @GetMapping("/template")
    public ResponseEntity<byte[]> template(@RequestParam(defaultValue="xlsx") String format) {
        if (!"xlsx".equalsIgnoreCase(format)) throw new IllegalArgumentException("format must be xlsx");
        return ResponseEntity.ok().contentType(XLSX).header(HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename("evaluation-dataset-template.xlsx").build().toString())
                .body(service.templateWorkbook());
    }

    @PostMapping(value="/{datasetId}/imports/validate", consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    public ImportPreview validateImport(@PathVariable String datasetId, @RequestParam("file") MultipartFile file,
            @RequestParam(defaultValue="ADD_ONLY") ImportStrategy strategy,
            HttpServletRequest request) throws java.io.IOException {
        byte[] bytes=readUpload(file);
        return "json".equalsIgnoreCase(extension(file.getOriginalFilename()))
                ?service.previewJson(userId(request),datasetId,new String(bytes,StandardCharsets.UTF_8),strategy)
                :service.previewWorkbook(userId(request),datasetId,bytes,strategy);
    }

    @PostMapping(value="/{datasetId}/imports", consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    public ImportResult importFile(@PathVariable String datasetId, @RequestParam("file") MultipartFile file,
            @RequestParam(defaultValue="ADD_ONLY") ImportStrategy strategy,
            @RequestParam long expectedRevision,
            HttpServletRequest request) throws java.io.IOException {
        byte[] bytes=readUpload(file);
        return "json".equalsIgnoreCase(extension(file.getOriginalFilename()))
                ?service.importJson(userId(request),datasetId,new String(bytes,StandardCharsets.UTF_8),strategy,expectedRevision)
                :service.importWorkbook(userId(request),datasetId,bytes,strategy,expectedRevision);
    }

    @GetMapping("/{datasetId}/available-sources")
    public PagedResult<com.example.raglab.application.DocumentSummary> sourceCandidates(
            @PathVariable String datasetId,@RequestParam(defaultValue="0") int page,
            @RequestParam(defaultValue="20") int size,@RequestParam(required=false) String query,
            HttpServletRequest request) {
        return service.availableSources(userId(request),datasetId,page,size,query);
    }

    private byte[] readUpload(MultipartFile file) throws java.io.IOException {
        if(file==null||file.isEmpty()) throw new IllegalArgumentException("file is required");
        service.validateUploadSize(file.getSize());
        return file.getBytes();
    }
    private String extension(String filename) {
        if(filename==null||!filename.contains(".")) throw new IllegalArgumentException("file extension must be .json or .xlsx");
        String extension=filename.substring(filename.lastIndexOf('.')+1).toLowerCase(java.util.Locale.ROOT);
        if(!extension.equals("json")&&!extension.equals("xlsx"))throw new IllegalArgumentException("file extension must be .json or .xlsx");
        return extension;
    }
    private long userId(HttpServletRequest request) {
        AuthUser user=(AuthUser)request.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE);
        if(user==null)throw new IllegalStateException("Authenticated user is required");
        return user.userId();
    }
    public record RevisionRequest(Long expectedRevision) {}
    public record CopyDatasetRequest(String name) {}
    public record CopyCaseRequest(String caseCode,String name,Long expectedRevision) {}
}
