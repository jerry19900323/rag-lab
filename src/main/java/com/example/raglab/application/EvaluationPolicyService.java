package com.example.raglab.application;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import com.example.raglab.application.EvaluationDatasetDtos.DatasetStatus;
import com.example.raglab.application.EvaluationDatasetDtos.DatasetView;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Manages institution-scoped evaluation policies and validates registered evaluator capabilities. */
@Service
public class EvaluationPolicyService {
    @org.springframework.beans.factory.annotation.Value("${rag.evaluation.models.allow-external-data:false}")
    private boolean evaluationExternalDataAllowed;
    private final JdbcTemplate jdbc;
    private final UserAccountStore users;
    private final EvaluationEngine engine;
    private final ModelSelectionResolver models;
    private final EvaluationPolicySettings settings;
    private final JsonMapper json = new JsonMapper();

    public EvaluationPolicyService(JdbcTemplate jdbc, UserAccountStore users, EvaluationEngine engine,
            ModelSelectionResolver models,EvaluationPolicySettings settings) {
        this.jdbc=jdbc; this.users=users; this.engine=engine; this.models=models;this.settings=settings;
    }

    public List<Template> templates() {
        return List.of(
                template("QUICK_REGRESSION", "Quick regression", "RULE_ONLY", List.of("ROUTE_MATCH", "ANSWER_BEHAVIOR", "KEYWORD_MATCH", "SOURCE_MATCH", "CITATION_ACCURACY")),
                template("RETRIEVAL_ONLY", "Retrieval only", "RULE_ONLY", List.of("RETRIEVAL_RECALL")),
                template("STANDARD_HYBRID", "Standard hybrid", "HARD_GATE_AND_WEIGHTED", List.of("ANSWER_CORRECTNESS", "SEMANTIC_SIMILARITY", "FAITHFULNESS", "CITATION_ACCURACY")),
                template("STRICT_FACTUAL", "Strict factual", "HARD_GATE_AND_WEIGHTED", List.of("ANSWER_CORRECTNESS", "ANSWER_COMPLETENESS", "FAITHFULNESS", "CITATION_SUPPORT", "HALLUCINATION")));
    }

    private Template template(String code,String name,String aggregation,List<String> dimensions) {
        List<DimensionConfig> configs=dimensions.stream().map(codeValue -> new DimensionConfig(codeValue,
                evaluatorFor(codeValue), true, true, 1.0, 1.0, false, dimensions.indexOf(codeValue), Map.of())).toList();
        return new Template(code,name,"Reusable starter policy; defaults are not calibrated standards",aggregation,configs);
    }

    public List<EvaluationEngine.EvaluatorDescriptor> evaluators() { return engine.registry(); }
    public Map<String,Object> modelAvailability(ModelPurpose purpose) {
        ModelResolution resolution=models.resolveDetailed(purpose);
        return resolution.model().<Map<String,Object>>map(model->{
            String status;
            if(!model.provider().supports(purpose))status="UNSUPPORTED_PROVIDER";
            else if(purpose!=ModelPurpose.EMBEDDING&&model.provider()!=ModelProvider.OLLAMA&&!evaluationExternalDataAllowed)status="PERMISSION_DENIED";
            else status="AVAILABLE";
            return Map.of("purpose",purpose.name(),"status",status,"provider",model.provider().name(),"modelId",model.modelId());})
                .orElse(Map.of("purpose",purpose.name(),"status",resolution.status()==ModelResolution.Status.CONNECTION_DISABLED?"MODEL_DISABLED":"MODEL_NOT_CONFIGURED","reason",resolution.status().name()));
    }
    public List<EvaluationEngine.DimensionDescriptor> dimensions() {
        return List.of(
                dim("ANSWER_CORRECTNESS","Answer correctness","Judge assessment against supplied reference facts and answers","LLM_JUDGE","NUMBER",true,null,List.of("actualAnswer","referenceAnswerOrFacts")),
                dim("ANSWER_RELEVANCE","Answer relevance","Judge assessment of whether the response addresses the question","LLM_JUDGE","NUMBER",true,null,List.of("question","actualAnswer")),
                dim("ANSWER_COMPLETENESS","Answer completeness","Judge assessment of requested fact coverage","LLM_JUDGE","NUMBER",true,null,List.of("referenceFacts","actualAnswer")),
                dim("FAITHFULNESS","Faithfulness","Support by original evidence used for the answer","LLM_JUDGE","NUMBER",true,null,List.of("actualEvidenceText")),
                dim("SEMANTIC_SIMILARITY","Reference answer similarity","Cosine similarity of reference answer and generated answer; not correctness probability","SEMANTIC","NUMBER",true,null,List.of("referenceAnswer","actualAnswer")),
                dim("QUESTION_ANSWER_SIMILARITY","Question-answer vector similarity","Text vector proximity only; not relevance or correctness","SEMANTIC","NUMBER",true,null,List.of("question","actualAnswer")),
                dim("CITATION_ACCURACY","Citation accuracy","Expected source was cited; does not assert semantic citation correctness","RULE","BOOLEAN",true,null,List.of("expectedSources","actualCitedSources")),
                dim("CITATION_SUPPORT","Semantic citation support","Whether cited original text supports the associated claim","LLM_JUDGE","NUMBER",true,null,List.of("actualEvidenceText","actualCitations")),
                dim("SOURCE_MATCH","Source match","Expected source entered the answer context","RULE","BOOLEAN",true,null,List.of("expectedSources","actualContextSources")),
                dim("ROUTE_MATCH","Route match","Expected final route matches","RULE","BOOLEAN",true,null,List.of("expectedRoute","actualRoute")),
                dim("ANSWER_BEHAVIOR","Answer behavior","Expected answer/refusal/partial/clarify behavior","RULE","BOOLEAN",true,null,List.of("expectedBehavior","actualBehavior")),
                dim("KEYWORD_MATCH","Keyword match","Required and forbidden literal terms","RULE","BOOLEAN",true,null,List.of("keywords","actualAnswer")),
                dim("RETRIEVAL_RECALL","Retrieval recall","Expected source recall at K","RETRIEVAL","NUMBER",true,null,List.of("expectedSources","retrievedSources")),
                dim("MRR","Mean reciprocal rank","Reciprocal rank of the first expected source","RETRIEVAL","NUMBER",true,null,List.of("expectedSources","retrievedSources")),
                dim("RETRIEVAL_PRECISION","Retrieval precision","Precision against labeled sources","RETRIEVAL","NUMBER",false,"Per-turn precision is not currently retained",List.of("relevanceLabels")),
                dim("RETRIEVAL_HIT_RATE","Retrieval hit rate","Expected source hit rate","RETRIEVAL","NUMBER",false,"Not independently registered for per-turn scoring",List.of("expectedSources")),
                dim("NDCG","NDCG","Normalized discounted cumulative gain","RETRIEVAL","NUMBER",false,"Graded relevance labels are not available",List.of("gradedRelevance")),
                dim("HALLUCINATION","Hallucination","Evidence-based unsupported or contradicted claim assessment","LLM_JUDGE","NUMBER",true,null,List.of("actualAnswer","actualEvidenceText")),
                dim("PERFORMANCE","Performance","Execution latency statistics; reported separately from answer quality","RULE","NUMBER",true,null,List.of("durationMs")),
                dim("TOKEN_USAGE","Token usage","Observed model token totals; reported separately from answer quality","RULE","NUMBER",true,null,List.of("tokenUsage")),
                dim("CONTEXT_CONSISTENCY","Context consistency","Multi-turn history and reference resolution assessment","LLM_JUDGE","NUMBER",true,null,List.of("history","actualAnswer")))
                .stream().map(this::withLiveAvailability).toList();
    }

    private EvaluationEngine.DimensionDescriptor dim(String code,String name,String description,String type,String data,
            boolean implemented,String reason,List<String> inputs) {
        boolean qualityWeighted=!List.of("PERFORMANCE","TOKEN_USAGE").contains(code);
        double min="SEMANTIC_SIMILARITY".equals(code)||"QUESTION_ANSWER_SIMILARITY".equals(code)?-1.0:
                "LLM_JUDGE".equals(type)?0.0:0.0;
        double max="LLM_JUDGE".equals(type)?4.0:1.0;
        return new EvaluationEngine.DimensionDescriptor(code,name,description,type,data,
                min,max,List.of("PERFORMANCE","TOKEN_USAGE").contains(code)?"LOWER_IS_BETTER":"HIGHER_IS_BETTER",qualityWeighted,
                true,true,inputs,implemented,implemented?"AVAILABLE":"NOT_IMPLEMENTED",reason,0.0,1.0);
    }

    private EvaluationEngine.DimensionDescriptor withLiveAvailability(EvaluationEngine.DimensionDescriptor descriptor) {
        if(!descriptor.implemented())return descriptor;
        String state="AVAILABLE",reason=null;
        if("LLM_JUDGE".equals(descriptor.evaluatorType())) {
            ModelResolution resolution=models.resolveDetailed(ModelPurpose.EVALUATION_JUDGE);
            if(resolution.model().isEmpty()){state=resolution.status()==ModelResolution.Status.CONNECTION_DISABLED?"MODEL_DISABLED":"MODEL_NOT_CONFIGURED";reason=resolution.status().name();}
            else if(!evaluationExternalDataAllowed){state="PERMISSION_DENIED";reason="EXTERNAL_EVALUATION_DATA_DISABLED";}
        } else if("SEMANTIC".equals(descriptor.evaluatorType())) {
            ModelResolution resolution=models.resolveDetailed(ModelPurpose.EMBEDDING);
            if(resolution.model().isEmpty()){state=resolution.status()==ModelResolution.Status.CONNECTION_DISABLED?"MODEL_DISABLED":"MODEL_NOT_CONFIGURED";reason=resolution.status().name();}
            else if(!List.of(ModelProvider.CLOUDFLARE,ModelProvider.OPENAI,ModelProvider.DASHSCOPE).contains(resolution.model().orElseThrow().provider())){state="UNSUPPORTED_PROVIDER";reason="EMBEDDING_ADAPTER_UNAVAILABLE";}
            else if(!evaluationExternalDataAllowed){state="PERMISSION_DENIED";reason="EXTERNAL_EVALUATION_DATA_DISABLED";}
        }
        return new EvaluationEngine.DimensionDescriptor(descriptor.code(),descriptor.name(),descriptor.description(),descriptor.evaluatorType(),descriptor.dataType(),descriptor.minimum(),descriptor.maximum(),descriptor.direction(),descriptor.supportsWeight(),descriptor.supportsThreshold(),descriptor.supportsHardGate(),descriptor.requiredInputs(),descriptor.implemented(),state,reason,descriptor.normalizedMinimum(),descriptor.normalizedMaximum());
    }

    public PagedResult<PolicyView> list(long userId,int page,int size,String query,String status) {
        page(page,size);if(status!=null&&!List.of("DRAFT","ACTIVE","ARCHIVED").contains(status))throw new IllegalArgumentException("Invalid policy status filter");AuthUser user=active(userId); String scope=user.isAdmin()?"1=1":"institution_id <=> ?";
        List<Object> args=new ArrayList<>();if(!user.isAdmin())args.add(user.departmentId());
        String q=query==null||query.isBlank()?null:query.strip();args.add(q);args.add(q);args.add(status);args.add(status);
        Long total=jdbc.queryForObject("SELECT COUNT(*) FROM rag_evaluation_policies WHERE "+scope+" AND (? IS NULL OR LOCATE(LOWER(?),LOWER(name))>0) AND (? IS NULL OR status=?)",Long.class,args.toArray());
        args.add(size);args.add((long)page*size);
        List<PolicyView> rows=jdbc.query("SELECT * FROM rag_evaluation_policies WHERE "+scope+" AND (? IS NULL OR LOCATE(LOWER(?),LOWER(name))>0) AND (? IS NULL OR status=?) ORDER BY updated_at DESC LIMIT ? OFFSET ?",this::map,args.toArray());
        return PagedResult.of(rows,page,size,total==null?0:total);
    }

    @Transactional public PolicyView create(long userId,PolicyInput input) {
        AuthUser user=active(userId);validateInput(input);String id=UUID.randomUUID().toString();Timestamp now=now();
        String code=input.code()==null||input.code().isBlank()?"POL_"+id.substring(0,8).toUpperCase():input.code().trim();
        if(!code.matches("[A-Za-z0-9_-]{1,80}"))throw new IllegalArgumentException("code must be 1..80 letters, digits, _ or -");
        jdbc.update("INSERT INTO rag_evaluation_policies(policy_id,code,name,description,institution_id,owner_id,status,revision,overall_pass_threshold,aggregation_mode,missing_metric_policy,review_policy,created_by,created_at,updated_at) VALUES(?,?,?,?,?,?,'DRAFT',1,?,?,?,?,?,?,?)",id,code,input.name().trim(),text(input.description()),user.departmentId(),userId,input.overallPassThreshold(),input.aggregationMode(),input.missingMetricPolicy(),input.reviewPolicy(),userId,now,now);
        replaceDimensions(id,input.dimensions());return get(userId,id);
    }

    @Transactional public PolicyView update(long userId,String id,PolicyInput input) {
        if(input==null||input.expectedRevision()==null)throw new IllegalArgumentException("expectedRevision is required");
        Map<String,Object> old=row(userId,id,true);if(!"DRAFT".equals(old.get("status")))throw new IllegalArgumentException("Only DRAFT policies are editable");
        if(((Number)old.get("revision")).longValue()!=input.expectedRevision())throw new EvaluationPolicyConflictException("POLICY_REVISION_CONFLICT");
        validateInput(input);int changed=jdbc.update("UPDATE rag_evaluation_policies SET name=?,description=?,overall_pass_threshold=?,aggregation_mode=?,missing_metric_policy=?,review_policy=?,revision=revision+1,updated_at=? WHERE policy_id=? AND revision=?",input.name().trim(),text(input.description()),input.overallPassThreshold(),input.aggregationMode(),input.missingMetricPolicy(),input.reviewPolicy(),now(),id,input.expectedRevision());
        if(changed!=1)throw new EvaluationPolicyConflictException("POLICY_REVISION_CONFLICT");replaceDimensions(id,input.dimensions());return get(userId,id);
    }

    public PolicyView get(long userId,String id){row(userId,id,false);return jdbc.query("SELECT * FROM rag_evaluation_policies WHERE policy_id=?",this::map,id).get(0);}
    public PolicyView copy(long userId,String id,String name){PolicyView source=get(userId,id);PolicyInput input=new PolicyInput(null,name,source.description(),source.overallPassThreshold(),source.aggregationMode(),source.missingMetricPolicy(),source.reviewPolicy(),source.dimensions(),null);return create(userId,input);}
    @Transactional public PolicyView setStatus(long userId,String id,String status,Long revision){Map<String,Object> old=row(userId,id,true);if(revision==null||((Number)old.get("revision")).longValue()!=revision)throw new EvaluationPolicyConflictException("POLICY_REVISION_CONFLICT");if(!List.of("ACTIVE","ARCHIVED","DRAFT").contains(status))throw new IllegalArgumentException("Invalid policy status");if("ACTIVE".equals(status)){PolicyView policy=get(userId,id);Validation validation=validateExecutable(policy);if(!validation.valid())throw new IllegalArgumentException("Policy cannot be activated: "+validation.errors());}int updated=jdbc.update("UPDATE rag_evaluation_policies SET status=?,revision=revision+1,updated_at=? WHERE policy_id=? AND revision=?",status,now(),id,revision);if(updated!=1)throw new EvaluationPolicyConflictException("POLICY_REVISION_CONFLICT");return get(userId,id);}
    @Transactional public void delete(long userId,String id){row(userId,id,true);Long tasks=jdbc.queryForObject("SELECT COUNT(*) FROM rag_evaluation_tasks WHERE evaluation_policy_id=?",Long.class,id);if(tasks!=null&&tasks>0)throw new IllegalArgumentException("Policy has associated tasks and cannot be deleted");jdbc.update("DELETE FROM rag_evaluation_policies WHERE policy_id=?",id);}

    public Validation validate(long userId,String id){PolicyView policy=get(userId,id);return validateExecutable(policy);}
    public Validation compatibility(long userId,String id,String datasetId,EvaluationDatasetService datasets){
        DatasetView dataset=datasets.get(userId,datasetId);Validation validation=validate(userId,id);
        List<String> errors=new ArrayList<>(validation.errors());if(dataset.status()!=DatasetStatus.ACTIVE)errors.add("DATASET_NOT_ACTIVE");
        return new Validation(errors.isEmpty(),validation.dimensions(),errors);
    }
    private Validation validateExecutable(PolicyView policy){List<String> errors=new ArrayList<>();List<DimensionAvailability> availability=new ArrayList<>();double enabledWeight=0;for(DimensionConfig dimension:policy.dimensions())if(dimension.enabled()){
        if(dimension.weight()!=null)enabledWeight+=dimension.weight();
        EvaluationEngine.DimensionDescriptor descriptor=dimensions().stream().filter(d->d.code().equals(dimension.dimensionCode())).findFirst().orElse(null);
        String state=descriptor==null?"INVALID_CONFIGURATION":!descriptor.implemented()?"NOT_IMPLEMENTED":"AVAILABLE";
        String reason=descriptor==null?"Unknown dimension":descriptor.unavailableReason();
        if(descriptor!=null&&descriptor.implemented()&&dimension.evaluatorCode().equals("LLM_JUDGE")){var resolution=models.resolveDetailed(ModelPurpose.EVALUATION_JUDGE);state=resolution.status()==ModelResolution.Status.RESOLVED?"AVAILABLE":"MODEL_NOT_CONFIGURED";reason=resolution.status().name();if(resolution.model().isPresent()&&resolution.model().get().provider()!=ModelProvider.OLLAMA&&!evaluationExternalDataAllowed){state="PERMISSION_DENIED";reason="EXTERNAL_EVALUATION_DATA_DISABLED";}}
        if(descriptor!=null&&descriptor.implemented()&&dimension.evaluatorCode().equals("EMBEDDING_SIMILARITY")){var resolution=models.resolveDetailed(ModelPurpose.EMBEDDING);state=resolution.status()==ModelResolution.Status.RESOLVED?"AVAILABLE":"MODEL_NOT_CONFIGURED";reason=resolution.status().name();if(resolution.model().isPresent()&&!List.of(ModelProvider.CLOUDFLARE,ModelProvider.OPENAI,ModelProvider.DASHSCOPE).contains(resolution.model().get().provider())){state="UNSUPPORTED_PROVIDER";reason="EMBEDDING_ADAPTER_UNAVAILABLE";}else if(resolution.model().isPresent()&&!evaluationExternalDataAllowed){state="PERMISSION_DENIED";reason="EXTERNAL_EVALUATION_DATA_DISABLED";}}
        availability.add(new DimensionAvailability(dimension.dimensionCode(),state,reason));if(dimension.required()&&!"AVAILABLE".equals(state))errors.add(dimension.dimensionCode()+":"+state);
        if(!"RULE_ONLY".equals(policy.aggregationMode())&&descriptor!=null){if(!descriptor.supportsWeight())errors.add(dimension.dimensionCode()+":WEIGHT_NOT_SUPPORTED");if(dimension.weight()==null)errors.add(dimension.dimensionCode()+":WEIGHT_REQUIRED");}
    }if(policy.dimensions().stream().noneMatch(DimensionConfig::enabled))errors.add("NO_ENABLED_DIMENSIONS");
        if(!"RULE_ONLY".equals(policy.aggregationMode())){if(policy.overallPassThreshold()==null)errors.add("OVERALL_THRESHOLD_REQUIRED");if(enabledWeight<=0)errors.add("POSITIVE_WEIGHT_REQUIRED");}
        return new Validation(errors.isEmpty(),availability,errors);}

    public PolicyView createFromTemplate(long userId,String templateCode,String name){Template t=templates().stream().filter(x->x.code().equals(templateCode)).findFirst().orElseThrow(()->new IllegalArgumentException("Unknown template"));return create(userId,new PolicyInput(null,name,t.description(),null,t.aggregationMode(),"REQUIRE_ALL","REVIEW_REQUIRED",t.dimensions(),null));}

    public List<Map<String,Object>> associatedTasks(long userId,String id){get(userId,id);return jdbc.queryForList("SELECT task_id,task_name,status,evaluation_policy_revision,created_at FROM rag_evaluation_tasks WHERE evaluation_policy_id=? ORDER BY created_at DESC",id);}
    public Map<String,Object> taskSnapshot(long userId,String taskId){AuthUser user=active(userId);String scope=user.isAdmin()?"1=1":"created_by=? AND institution_id <=> ?";List<Object> args=new ArrayList<>();args.add(taskId);if(!user.isAdmin()){args.add(userId);args.add(user.departmentId());}return jdbc.query("SELECT evaluation_policy_id,evaluation_policy_revision,evaluation_policy_snapshot_json FROM rag_evaluation_tasks WHERE task_id=? AND "+scope,rs->rs.next()?Map.of("policyId",nullSafe(rs.getString(1)),"revision",rs.getObject(2)==null?0:rs.getLong(2),"snapshot",rs.getString(3)==null?Map.of():parse(rs.getString(3))):Map.<String,Object>of(),args.toArray());}

    private void replaceDimensions(String id,List<DimensionConfig> dimensions){jdbc.update("DELETE FROM rag_evaluation_policy_dimensions WHERE policy_id=?",id);int order=0;for(DimensionConfig d:dimensions){jdbc.update("INSERT INTO rag_evaluation_policy_dimensions(dimension_id,policy_id,dimension_code,evaluator_code,enabled,required,weight,pass_threshold,hard_gate,sort_order,configuration_json) VALUES(?,?,?,?,?,?,?,?,?,?,?)",UUID.randomUUID().toString(),id,d.dimensionCode(),d.evaluatorCode(),d.enabled(),d.required(),d.weight(),d.passThreshold(),d.hardGate(),d.sortOrder()==null?order++:d.sortOrder(),write(d.configuration()));}}
    private void validateInput(PolicyInput input){if(input==null||input.name()==null||input.name().isBlank()||input.name().length()>settings.maxNameCharacters())throw new IllegalArgumentException("name exceeds configured policy limit");if(!List.of("RULE_ONLY","WEIGHTED","HARD_GATE_AND_WEIGHTED").contains(input.aggregationMode()))throw new IllegalArgumentException("Invalid aggregationMode");if(!List.of("REQUIRE_ALL","IGNORE_OPTIONAL").contains(input.missingMetricPolicy()))throw new IllegalArgumentException("Invalid missingMetricPolicy");if(!List.of("REVIEW_REQUIRED","AUTO_FAIL").contains(input.reviewPolicy()))throw new IllegalArgumentException("Invalid reviewPolicy");if(input.dimensions()==null||input.dimensions().size()>settings.maxDimensions())throw new IllegalArgumentException("dimensions exceed configured limit");java.util.Set<String> seen=new java.util.HashSet<>();List<String> judgeDimensions=new ArrayList<>();for(DimensionConfig d:input.dimensions()){if(d==null||d.dimensionCode()==null||!seen.add(d.dimensionCode()))throw new IllegalArgumentException("Duplicate or empty dimension");dimensions().stream().filter(known->known.code().equals(d.dimensionCode())).findFirst().orElseThrow(()->new IllegalArgumentException("Unknown evaluation dimension: "+d.dimensionCode()));if(d.weight()!=null&&(d.weight()<0||d.weight()>settings.maxWeight()||!Double.isFinite(d.weight())))throw new IllegalArgumentException("Invalid dimension weight");if(d.passThreshold()!=null&&(d.passThreshold()<0||d.passThreshold()>1||!Double.isFinite(d.passThreshold())))throw new IllegalArgumentException("Invalid normalized passThreshold");if(d.hardGate()&&(!d.required()||d.passThreshold()==null))throw new IllegalArgumentException("hardGate requires required=true and passThreshold");if(!evaluatorCompatible(d.dimensionCode(),d.evaluatorCode()))throw new IllegalArgumentException("Evaluator does not match dimension");if(write(d.configuration()).length()>settings.maxConfigurationCharacters())throw new IllegalArgumentException("Dimension configuration exceeds configured limit");if("LLM_JUDGE".equals(d.evaluatorCode()))judgeDimensions.add(d.dimensionCode());if("EMBEDDING_SIMILARITY".equals(d.evaluatorCode())){Map<String,Object> config=new LinkedHashMap<>(d.configuration());String expectedMode="QUESTION_ANSWER_SIMILARITY".equals(d.dimensionCode())?"QUESTION_ANSWER":"REFERENCE_ANSWER";config.putIfAbsent("mode",expectedMode);if(!expectedMode.equals(String.valueOf(config.get("mode"))))throw new IllegalArgumentException("Embedding mode does not match dimension: "+d.dimensionCode());List<String> errors=engine.validateConfiguration(d.evaluatorCode(),config);if(!errors.isEmpty())throw new IllegalArgumentException("Invalid embedding configuration: "+errors);}}if(!judgeDimensions.isEmpty()){List<String> errors=engine.validateConfiguration("LLM_JUDGE",Map.of("dimensionCodes",List.copyOf(judgeDimensions)));if(!errors.isEmpty())throw new IllegalArgumentException("Invalid judge configuration: "+errors);}if(input.overallPassThreshold()!=null&&(input.overallPassThreshold()<0||input.overallPassThreshold()>1))throw new IllegalArgumentException("overallPassThreshold must be normalized to [0,1]");}
    private boolean evaluatorCompatible(String dimension,String evaluator){if(List.of("ANSWER_BEHAVIOR","CITATION_ACCURACY").contains(dimension))return List.of("RULE_BASED","LLM_JUDGE").contains(evaluator);return evaluator.equals(evaluatorFor(dimension));}
    private String evaluatorFor(String dim){return switch(dim){case "RETRIEVAL_RECALL","MRR","RETRIEVAL_PRECISION","RETRIEVAL_HIT_RATE","NDCG"->"RETRIEVAL_METRICS";case "SEMANTIC_SIMILARITY","QUESTION_ANSWER_SIMILARITY"->"EMBEDDING_SIMILARITY";case "ANSWER_CORRECTNESS","FAITHFULNESS","ANSWER_RELEVANCE","ANSWER_COMPLETENESS","HALLUCINATION","CITATION_SUPPORT","CONTEXT_CONSISTENCY"->"LLM_JUDGE";default->"RULE_BASED";};}
    private PolicyView map(ResultSet rs,int row)throws java.sql.SQLException{String id=rs.getString("policy_id");List<DimensionConfig> dims=jdbc.query("SELECT * FROM rag_evaluation_policy_dimensions WHERE policy_id=? ORDER BY sort_order",(r,n)->new DimensionConfig(r.getString("dimension_code"),r.getString("evaluator_code"),r.getBoolean("enabled"),r.getBoolean("required"),nullableNumber(r,"weight"),nullableNumber(r,"pass_threshold"),r.getBoolean("hard_gate"),r.getInt("sort_order"),parse(r.getString("configuration_json"))),id);return new PolicyView(id,rs.getString("code"),rs.getString("name"),rs.getString("description"),rs.getString("institution_id"),rs.getLong("owner_id"),rs.getString("status"),rs.getLong("revision"),nullableNumber(rs,"overall_pass_threshold"),rs.getString("aggregation_mode"),rs.getString("missing_metric_policy"),rs.getString("review_policy"),dims,rs.getTimestamp("created_at").toInstant(),rs.getTimestamp("updated_at").toInstant());}
    private Map<String,Object> row(long userId,String id,boolean lock){AuthUser u=active(userId);String q="SELECT * FROM rag_evaluation_policies WHERE policy_id=? AND "+(u.isAdmin()?"1=1":"institution_id <=> ?")+(lock?" FOR UPDATE":"");List<Map<String,Object>> r=u.isAdmin()?jdbc.queryForList(q,id):jdbc.queryForList(q,id,u.departmentId());if(r.isEmpty())throw new IllegalArgumentException("Evaluation policy not found");return r.get(0);}
    private AuthUser active(long id){return users.findById(id).filter(AuthUser::isActive).orElseThrow(AccessDeniedException::new);}
    private Double nullableNumber(ResultSet rs,String column)throws java.sql.SQLException{Object value=rs.getObject(column);return value instanceof Number number?number.doubleValue():null;}
    private static void page(int p,int s){if(p<0||s<1||s>200)throw new IllegalArgumentException("Invalid page or size");}
    private static Timestamp now(){return Timestamp.from(Instant.now());}private static String text(String s){return s==null?"":s;}private String write(Object o){try{return json.writeValueAsString(o);}catch(Exception e){throw new IllegalStateException(e);}}private Map<String,Object> parse(String s){try{return json.readValue(s,new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});}catch(Exception e){return Map.of();}}private static String nullSafe(String s){return s==null?"":s;}

    public record DimensionConfig(String dimensionCode,String evaluatorCode,boolean enabled,boolean required,Double weight,Double passThreshold,boolean hardGate,Integer sortOrder,Map<String,Object> configuration){public DimensionConfig{configuration=configuration==null?Map.of():Map.copyOf(configuration);}}
    public record PolicyInput(String code,String name,String description,Double overallPassThreshold,String aggregationMode,String missingMetricPolicy,String reviewPolicy,List<DimensionConfig> dimensions,Long expectedRevision){}
    public record PolicyView(String id,String code,String name,String description,String institutionId,long ownerId,String status,long revision,Double overallPassThreshold,String aggregationMode,String missingMetricPolicy,String reviewPolicy,List<DimensionConfig> dimensions,Instant createdAt,Instant updatedAt){}
    public record Template(String code,String name,String description,String aggregationMode,List<DimensionConfig> dimensions){}
    public record Validation(boolean valid,List<DimensionAvailability> dimensions,List<String> errors){}
    public record DimensionAvailability(String dimensionCode,String status,String reason){}
}
