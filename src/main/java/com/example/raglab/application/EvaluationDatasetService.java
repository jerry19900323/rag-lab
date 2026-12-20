package com.example.raglab.application;

import static com.example.raglab.application.EvaluationDatasetDtos.*;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Manages department-scoped evaluation datasets using the relational store. */
@Service
public class EvaluationDatasetService {
    private final JdbcTemplate jdbc;
    private final UserAccountStore users;
    private final AccessPolicyService access;
    private final DocumentMetadataQuery documents;
    private final EvaluationDatasetSettings settings;
    private final JsonMapper json = new JsonMapper();

    public EvaluationDatasetService(JdbcTemplate jdbc, UserAccountStore users, AccessPolicyService access,
            DocumentMetadataQuery documents, EvaluationDatasetSettings settings) {
        this.jdbc = jdbc;
        this.users = users;
        this.access = access;
        this.documents = documents;
        this.settings = settings;
    }

    @Transactional
    public DatasetView create(long userId, DatasetInput input) {
        AuthUser user = activeUser(userId);
        if (input == null) throw new IllegalArgumentException("dataset body is required");
        String name = required(input.name(), EvaluationDatasetSettings.MAX_DATASET_NAME_CHARACTERS, "name");
        String description = optional(input.description(), EvaluationDatasetSettings.MAX_DESCRIPTION_CHARACTERS, "description");
        ScopeMode scope = input.scopeMode() == null ? ScopeMode.UNRESTRICTED : input.scopeMode();
        List<String> bases = validateKnowledgeBases(userId, scope, input.knowledgeBaseIds());
        String id = UUID.randomUUID().toString();
        Timestamp now = now();
        jdbc.update("INSERT INTO rag_evaluation_datasets (dataset_id,name,description,department_id,owner_id,"
                        + "scope_mode,status,revision,created_at,updated_at) VALUES (?,?,?,?,?,?,'DRAFT',1,?,?)",
                id, name, description, user.departmentId(), userId, scope.name(), now, now);
        replaceKnowledgeBases(id, bases, now);
        return dataset(userId, id);
    }

    @Transactional
    public DatasetView update(long userId, String id, DatasetInput input) {
        if (input == null || input.expectedRevision() == null)
            throw new IllegalArgumentException("expectedRevision is required");
        DatasetRow row = lockDataset(userId, id);
        requireEditable(row);
        checkRevision(row, input.expectedRevision());
        String name = required(input.name(), EvaluationDatasetSettings.MAX_DATASET_NAME_CHARACTERS, "name");
        String description = optional(input.description(), EvaluationDatasetSettings.MAX_DESCRIPTION_CHARACTERS, "description");
        ScopeMode scope = input.scopeMode() == null ? row.scopeMode : input.scopeMode();
        List<String> bases = validateKnowledgeBases(userId, scope, input.knowledgeBaseIds());
        jdbc.update("UPDATE rag_evaluation_datasets SET name=?,description=?,scope_mode=?,revision=revision+1,"
                + "updated_at=? WHERE dataset_id=? AND revision=?", name, description, scope.name(), now(), id,
                row.revision);
        replaceKnowledgeBases(id, bases, now());
        return dataset(userId, id);
    }

    public DatasetView get(long userId, String id) {
        DatasetRow row = requireDataset(userId, id);
        return view(row, knowledgeBases(id), counts(id));
    }

    public PagedResult<DatasetView> list(long userId, int page, int size, String query,
            DatasetStatus status, String knowledgeBaseId, Long createdBy, String sort) {
        validatePage(page, size);
        AuthUser user = activeUser(userId);
        if (createdBy != null && !user.isAdmin() && createdBy != userId) throw new AccessDeniedException();
        if (knowledgeBaseId != null) access.requireReadBase(userId, knowledgeBaseId);
        String order = switch (sort == null ? "updatedAt" : sort) {
            case "name" -> "d.name ASC, d.dataset_id ASC";
            case "createdAt" -> "d.created_at DESC, d.dataset_id ASC";
            case "updatedAt" -> "d.updated_at DESC, d.dataset_id ASC";
            default -> throw new IllegalArgumentException("sort must be name, createdAt, or updatedAt");
        };
        String ownerClause = user.isAdmin() ? "1=1" : "d.department_id = ?";
        List<Object> args = new ArrayList<>();
        if (!user.isAdmin()) args.add(user.departmentId());
        args.add(query == null || query.isBlank() ? null : query.strip());
        args.add(query == null || query.isBlank() ? null : query.strip());
        args.add(status == null ? null : status.name());
        args.add(knowledgeBaseId);
        args.add(createdBy);
        args.add(size);
        args.add(page * size);
        String filters = ownerClause + " AND (? IS NULL OR LOCATE(LOWER(?),LOWER(d.name))>0)"
                + " AND (? IS NULL OR d.status=?) AND (? IS NULL OR EXISTS (SELECT 1 FROM "
                + "rag_evaluation_dataset_knowledge_bases f WHERE f.dataset_id=d.dataset_id AND "
                + "f.knowledge_base_id=?)) AND (? IS NULL OR d.owner_id=?)";
        // Repeat nullable parameters so prepared statements remain portable across MySQL modes.
        List<Object> values = new ArrayList<>();
        if (!user.isAdmin()) values.add(user.departmentId());
        String text = query == null || query.isBlank() ? null : query.strip();
        values.add(text); values.add(text);
        String statusValue = status == null ? null : status.name();
        values.add(statusValue); values.add(statusValue);
        values.add(knowledgeBaseId); values.add(knowledgeBaseId);
        values.add(createdBy); values.add(createdBy);
        long total = jdbc.queryForObject("SELECT COUNT(*) FROM rag_evaluation_datasets d WHERE " + filters,
                Long.class, values.toArray());
        List<Object> pageValues = new ArrayList<>(values);
        pageValues.add(size);
        pageValues.add((long) page * size);
        List<DatasetListRow> selected = jdbc.query("SELECT d.dataset_id,d.name,d.description,d.department_id,d.owner_id,"
                        + "d.scope_mode,d.status,d.revision,d.created_at,d.updated_at,"
                        + "(SELECT COUNT(*) FROM rag_evaluation_cases c WHERE c.dataset_id=d.dataset_id) case_count,"
                        + "(SELECT COUNT(*) FROM rag_evaluation_cases c WHERE c.dataset_id=d.dataset_id AND c.enabled=1) enabled_count,"
                        + "(SELECT COUNT(*) FROM rag_evaluation_turns t JOIN rag_evaluation_cases c ON c.case_id=t.case_id "
                        + "WHERE c.dataset_id=d.dataset_id) turn_count "
                        + "FROM rag_evaluation_datasets d WHERE "
                        + filters + " ORDER BY " + order + " LIMIT ? OFFSET ?", (rs, n) -> {
                    DatasetRow row = mapDataset(rs);
                    return new DatasetListRow(row, new Counts(rs.getLong("case_count"),
                            rs.getLong("enabled_count"), rs.getLong("turn_count")));
                }, pageValues.toArray());
        List<DatasetView> rows;
        if (selected.isEmpty()) rows = List.of();
        else {
            List<String> selectedIds = selected.stream().map(item -> item.dataset.id).toList();
            java.util.Map<String, List<String>> basesByDataset = new java.util.HashMap<>();
            jdbc.query("SELECT dataset_id,knowledge_base_id FROM rag_evaluation_dataset_knowledge_bases WHERE dataset_id IN ("
                    + marks(selectedIds.size()) + ") ORDER BY dataset_id,knowledge_base_id", rs -> {
                basesByDataset.computeIfAbsent(rs.getString("dataset_id"), ignored -> new ArrayList<>())
                        .add(rs.getString("knowledge_base_id"));
            }, selectedIds.toArray());
            rows = selected.stream().map(item -> view(item.dataset,
                    basesByDataset.getOrDefault(item.dataset.id, List.of()), item.counts)).toList();
        }
        return PagedResult.of(rows, page, size, total == 0 ? 0 : total);
    }

    @Transactional
    public void delete(long userId, String id, long expectedRevision) {
        DatasetRow dataset=lockDataset(userId,id);
        checkRevision(dataset,expectedRevision);
        jdbc.update("DELETE FROM rag_evaluation_datasets WHERE dataset_id=?", id);
    }

    @Transactional
    public DatasetView setStatus(long userId, String id, DatasetStatus status, Long expectedRevision) {
        if (status == null || expectedRevision == null) throw new IllegalArgumentException("status and expectedRevision are required");
        DatasetRow row = lockDataset(userId, id);
        checkRevision(row, expectedRevision);
        if (status == DatasetStatus.ACTIVE) validateExecutableDataset(id);
        jdbc.update("UPDATE rag_evaluation_datasets SET status=?,revision=revision+1,updated_at=? "
                + "WHERE dataset_id=? AND revision=?", status.name(), now(), id, row.revision);
        return dataset(userId, id);
    }

    @Transactional
    public DatasetView copy(long userId, String id, String name) {
        DatasetRow source = requireDataset(userId, id);
        String copyId = UUID.randomUUID().toString();
        Timestamp timestamp = now();
        jdbc.update("INSERT INTO rag_evaluation_datasets (dataset_id,name,description,department_id,owner_id,"
                + "scope_mode,status,revision,created_at,updated_at) VALUES (?,?,?,?,?,?,'DRAFT',1,?,?)",
                copyId, required(name, EvaluationDatasetSettings.MAX_DATASET_NAME_CHARACTERS, "name"), source.description, source.departmentId, userId,
                source.scopeMode.name(), timestamp, timestamp);
        replaceKnowledgeBases(copyId, knowledgeBases(id), timestamp);
        for (String caseId : caseIds(id)) {
            CaseView view = getCase(userId, id, caseId);
            CaseInput input = new CaseInput(view.caseCode(), view.name(), view.description(), view.difficulty(),
                    view.tags(), view.enabled(), view.sortOrder(), view.turns().stream()
                    .map(this::toInput).toList(), null);
            insertCase(copyId, input, userId);
        }
        return dataset(userId, copyId);
    }

    public DatasetStats stats(long userId, String id) {
        requireDataset(userId, id);
        Long cases = scalar("SELECT COUNT(*) FROM rag_evaluation_cases WHERE dataset_id=?", id);
        Long enabled = scalar("SELECT COUNT(*) FROM rag_evaluation_cases WHERE dataset_id=? AND enabled=1", id);
        Long turns = scalar("SELECT COUNT(*) FROM rag_evaluation_turns t JOIN rag_evaluation_cases c "
                + "ON c.case_id=t.case_id WHERE c.dataset_id=?", id);
        Long scored = scalar("SELECT COUNT(*) FROM rag_evaluation_turns t JOIN rag_evaluation_cases c "
                + "ON c.case_id=t.case_id WHERE c.dataset_id=? AND t.evaluation_enabled=1", id);
        Long sources = scalar("SELECT COUNT(*) FROM rag_evaluation_expected_sources s JOIN rag_evaluation_turns t "
                + "ON s.turn_id=t.turn_id JOIN rag_evaluation_cases c ON c.case_id=t.case_id WHERE c.dataset_id=?", id);
        return new DatasetStats(cases, enabled, turns, scored, sources, unavailableSourceCount(userId, id));
    }

    @Transactional
    public CaseView saveCase(long userId, String datasetId, String caseId, CaseInput input) {
        if (input == null || input.expectedRevision() == null)
            throw new IllegalArgumentException("expectedRevision is required");
        DatasetRow dataset = lockDataset(userId, datasetId);
        requireEditable(dataset);
        checkRevision(dataset, input.expectedRevision());
        validateCaseInput(input);
        List<String> bases = knowledgeBases(datasetId);
        validateTurns(userId, dataset, input.turns(), bases);
        if (caseId == null) {
            int count = Math.toIntExact(scalar("SELECT COUNT(*) FROM rag_evaluation_cases WHERE dataset_id=?", datasetId));
            if (count >= settings.maxCases()) throw new IllegalArgumentException("Dataset case limit exceeded");
            insertCase(datasetId, input, userId);
        } else {
            CaseRow existing = requireCase(userId, datasetId, caseId);
            try {
                jdbc.update("UPDATE rag_evaluation_cases SET case_code=?,name=?,description=?,difficulty=?,tags_json=?,"
                                + "enabled=?,sort_order=?,updated_at=? WHERE case_id=? AND dataset_id=?",
                        input.caseCode().strip(), required(input.name(), EvaluationDatasetSettings.MAX_CASE_NAME_CHARACTERS, "name"), optional(input.description(), EvaluationDatasetSettings.MAX_DESCRIPTION_CHARACTERS,
                                "description"), (input.difficulty() == null ? Difficulty.MEDIUM : input.difficulty()).name(),
                        write(distinctStrings(input.tags(), settings.maxTags(), EvaluationDatasetSettings.MAX_TAG_CHARACTERS, "tags")),
                        input.enabled() == null || input.enabled(), input.sortOrder() == null ? 0 : input.sortOrder(),
                        now(), caseId, datasetId);
            } catch (DuplicateKeyException duplicate) {
                throw new ManagementConflictException("caseCode already exists in this dataset");
            }
            jdbc.update("DELETE FROM rag_evaluation_turns WHERE case_id=?", caseId);
            insertTurns(caseId, dataset, userId, input.turns());
        }
        bumpRevision(datasetId, dataset.revision);
        String resolvedCaseId = caseId == null ? findCaseId(datasetId, input.caseCode()) : caseId;
        return getCase(userId, datasetId, resolvedCaseId);
    }

    public PagedResult<CaseSummary> listCases(long userId, String datasetId, int page, int size,
            String caseCode, String text, Difficulty difficulty, String tag, Boolean enabled, Boolean multiTurn,
            ExpectedAnswerBehavior behavior, String sort) {
        validatePage(page, size);
        requireDataset(userId, datasetId);
        String order = switch (sort == null ? "sortOrder" : sort) {
            case "sortOrder" -> "c.sort_order,c.case_code,c.case_id";
            case "updatedAt" -> "c.updated_at DESC,c.case_code,c.case_id";
            case "caseCode" -> "c.case_code,c.case_id";
            default -> throw new IllegalArgumentException("sort must be sortOrder, updatedAt, or caseCode");
        };
        String where = "c.dataset_id=? AND (? IS NULL OR c.case_code=?) AND (? IS NULL OR "
                + "(LOCATE(LOWER(?),LOWER(c.name))>0 OR LOCATE(LOWER(?),LOWER(c.case_code))>0 OR EXISTS "
                + "(SELECT 1 FROM rag_evaluation_turns qt WHERE qt.case_id=c.case_id AND LOCATE(LOWER(?),LOWER(qt.question))>0))) "
                + "AND (? IS NULL OR c.difficulty=?) AND (? IS NULL OR JSON_CONTAINS(c.tags_json,JSON_QUOTE(?))) "
                + "AND (? IS NULL OR c.enabled=?) AND (? IS NULL OR ((SELECT COUNT(*) FROM rag_evaluation_turns mt "
                + "WHERE mt.case_id=c.case_id)>1)=?) AND (? IS NULL OR EXISTS (SELECT 1 FROM rag_evaluation_turns bt "
                + "WHERE bt.case_id=c.case_id AND bt.evaluation_enabled=1 AND bt.expected_answer_behavior=?))";
        List<Object> args = new ArrayList<>();
        args.add(datasetId); nullableTwice(args, caseCode); nullableFour(args, text);
        nullableTwice(args, difficulty == null ? null : difficulty.name()); nullableTwice(args, tag);
        nullableTwice(args, enabled); nullableTwice(args, multiTurn);
        nullableTwice(args, behavior == null ? null : behavior.name());
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM rag_evaluation_cases c WHERE " + where,
                Long.class, args.toArray());
        args.add(size); args.add((long) page * size);
        List<CaseSummary> items = jdbc.query("SELECT c.case_id,c.dataset_id,c.case_code,c.name,c.difficulty,"
                        + "c.tags_json,c.enabled,c.sort_order,c.updated_at,(SELECT COUNT(*) FROM rag_evaluation_turns t "
                        + "WHERE t.case_id=c.case_id) turn_count,(SELECT MIN(t.expected_answer_behavior) FROM "
                        + "rag_evaluation_turns t WHERE t.case_id=c.case_id AND t.evaluation_enabled=1) behavior,"
                        + "(SELECT t.question FROM rag_evaluation_turns t WHERE t.case_id=c.case_id ORDER BY t.turn_index LIMIT 1) preview "
                        + "FROM rag_evaluation_cases c WHERE " + where + " ORDER BY " + order + " LIMIT ? OFFSET ?",
                (rs, n) -> new CaseSummary(rs.getString("case_id"), rs.getString("dataset_id"),
                        rs.getString("case_code"), rs.getString("name"), Difficulty.valueOf(rs.getString("difficulty")),
                        readStrings(rs.getString("tags_json")), rs.getBoolean("enabled"), rs.getInt("sort_order"),
                        rs.getInt("turn_count") > 1, rs.getInt("turn_count"), enumValue(ExpectedAnswerBehavior.class,
                        rs.getString("behavior")), preview(rs.getString("preview")), instant(rs, "updated_at")), args.toArray());
        return PagedResult.of(items, page, size, total == null ? 0 : total);
    }

    public CaseView getCase(long userId, String datasetId, String caseId) {
        requireDataset(userId, datasetId);
        CaseRow row = requireCase(userId, datasetId, caseId);
        List<TurnView> turns = jdbc.query("SELECT turn_id,turn_index,question,evaluation_enabled,reference_answer,"
                        + "expected_answer_behavior,expected_route,required_keywords_json,forbidden_keywords_json,"
                        + "reference_facts_json,notes FROM rag_evaluation_turns WHERE case_id=? ORDER BY turn_index",
                (rs, n) -> new TurnView(rs.getString("turn_id"), rs.getInt("turn_index"), rs.getString("question"),
                        rs.getBoolean("evaluation_enabled"), rs.getString("reference_answer"),
                        enumValue(ExpectedAnswerBehavior.class, rs.getString("expected_answer_behavior")),
                        enumValue(ChatRoute.class, rs.getString("expected_route")),
                        readStrings(rs.getString("required_keywords_json")), readStrings(rs.getString("forbidden_keywords_json")),
                        readFacts(rs.getString("reference_facts_json")), rs.getString("notes"), List.of()), caseId);
        List<TurnView> withSources = turns.stream().map(turn -> new TurnView(turn.id(), turn.turnIndex(), turn.question(),
                turn.evaluationEnabled(), turn.referenceAnswer(), turn.expectedAnswerBehavior(), turn.expectedRoute(),
                turn.requiredKeywords(), turn.forbiddenKeywords(), turn.referenceFacts(), turn.notes(),
                sources(userId, turn.id()))).toList();
        return new CaseView(row.id, row.datasetId, row.caseCode, row.name, row.description, row.difficulty,
                readStrings(row.tagsJson), row.enabled, row.sortOrder, withSources.size() > 1,
                withSources.stream().filter(TurnView::evaluationEnabled).map(TurnView::expectedAnswerBehavior)
                        .filter(java.util.Objects::nonNull).findFirst().orElse(null), withSources, row.createdAt, row.updatedAt);
    }

    @Transactional
    public CaseView copyCase(long userId, String datasetId, String caseId, String newCaseCode,
            String newName, long expectedRevision) {
        CaseView source = getCase(userId, datasetId, caseId);
        CaseInput copied = new CaseInput(required(newCaseCode, EvaluationDatasetSettings.MAX_CASE_CODE_CHARACTERS, "caseCode"),
                newName == null || newName.isBlank() ? source.name() : newName,
                source.description(), source.difficulty(), source.tags(), source.enabled(), source.sortOrder(),
                source.turns().stream().map(this::toInput).toList(), expectedRevision);
        return saveCase(userId, datasetId, null, copied);
    }

    @Transactional
    public void deleteCase(long userId, String datasetId, String caseId, long expectedRevision) {
        DatasetRow dataset = lockDataset(userId, datasetId); requireEditable(dataset); checkRevision(dataset, expectedRevision);
        requireCase(userId, datasetId, caseId);
        jdbc.update("DELETE FROM rag_evaluation_cases WHERE case_id=?", caseId);
        bumpRevision(datasetId, dataset.revision);
    }

    @Transactional
    public void batchCases(long userId, String datasetId, BatchCaseAction action, boolean delete) {
        if (action == null || action.expectedRevision() == null) throw new IllegalArgumentException("expectedRevision is required");
        DatasetRow dataset = lockDataset(userId, datasetId); requireEditable(dataset); checkRevision(dataset, action.expectedRevision());
        List<String> ids = distinctIds(action.caseIds());
        if (ids.isEmpty() || ids.size() > settings.maxCases()) throw new IllegalArgumentException("caseIds is empty or too large");
        requireAllCases(datasetId, ids);
        String marks = marks(ids.size());
        if (delete) jdbc.update("DELETE FROM rag_evaluation_cases WHERE dataset_id=? AND case_id IN (" + marks + ")",
                prepend(datasetId, ids));
        else {
            if (action.enabled() == null) throw new IllegalArgumentException("enabled is required");
            jdbc.update("UPDATE rag_evaluation_cases SET enabled=?,updated_at=? WHERE dataset_id=? AND case_id IN ("
                    + marks + ")", prepend(action.enabled(), now(), datasetId, ids));
        }
        bumpRevision(datasetId, dataset.revision);
    }

    @Transactional
    public void reorderCases(long userId, String datasetId, ReorderCases request) {
        if (request == null || request.expectedRevision() == null) throw new IllegalArgumentException("expectedRevision is required");
        DatasetRow dataset = lockDataset(userId, datasetId); requireEditable(dataset); checkRevision(dataset, request.expectedRevision());
        List<String> ids = distinctIds(request.caseIds());
        requireAllCases(datasetId, ids);
        for (int i = 0; i < ids.size(); i++) jdbc.update("UPDATE rag_evaluation_cases SET sort_order=?,updated_at=? "
                + "WHERE dataset_id=? AND case_id=?", i, now(), datasetId, ids.get(i));
        bumpRevision(datasetId, dataset.revision);
    }

    public List<String> tags(long userId, String datasetId) {
        requireDataset(userId, datasetId);
        LinkedHashSet<String> all = new LinkedHashSet<>();
        jdbc.query("SELECT tags_json FROM rag_evaluation_cases WHERE dataset_id=? ORDER BY case_code",
                (rs, n) -> readStrings(rs.getString(1)), datasetId).forEach(all::addAll);
        return all.stream().sorted(String.CASE_INSENSITIVE_ORDER).toList();
    }

    public PagedResult<DocumentSummary> availableSources(long userId,String datasetId,int page,int size,String query) {
        validatePage(page,size);
        DatasetRow dataset=requireDataset(userId,datasetId);
        if(dataset.scopeMode==ScopeMode.NOT_REQUIRED) return PagedResult.of(List.of(),page,size,0);
        List<String> readableBases=access.readableBaseIds(userId);
        List<String> baseIds=dataset.scopeMode==ScopeMode.SPECIFIC
                ?knowledgeBases(datasetId).stream().filter(readableBases::contains).toList():readableBases;
        if(baseIds.isEmpty()) return PagedResult.of(List.of(),page,size,0);
        return PagedResult.of(documents.findDocumentsInBases(page,size,query,baseIds),page,size,
                documents.countDocumentsInBases(query,baseIds));
    }

    public void validateUploadSize(long bytes) {
        if(bytes<1||bytes>settings.maxImportBytes())
            throw new IllegalArgumentException("Import file exceeds the configured size limit");
    }

    public Metadata metadata() {
        return new Metadata(enumNames(DatasetStatus.class), enumNames(ScopeMode.class), enumNames(Difficulty.class),
                enumNames(ExpectedAnswerBehavior.class), enumNames(ChatRoute.class), enumNames(VersionPolicy.class),
                enumNames(ImportStrategy.class), List.of("sortOrder", "updatedAt", "caseCode"));
    }

    public EvaluationExport exportDataset(long userId, String datasetId) {
        DatasetView dataset = get(userId, datasetId);
        List<ExportCase> cases = caseIds(datasetId).stream().map(id -> getCase(userId, datasetId, id))
                .map(value -> new ExportCase(value.caseCode(), value.name(), value.description(), value.difficulty(),
                        value.tags(), value.enabled(), value.sortOrder(), value.turns().stream().map(this::toInput).toList()))
                .toList();
        return new EvaluationExport(1, new ExportDataset(dataset.name(), dataset.description(), dataset.scopeMode(),
                dataset.knowledgeBaseIds()), cases);
    }

    public String exportJson(long userId, String datasetId) {
        return write(exportDataset(userId, datasetId));
    }

    public byte[] exportWorkbook(long userId, String datasetId) {
        EvaluationExport exported = exportDataset(userId, datasetId);
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
             java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
            var casesSheet = workbook.createSheet("Cases");
            row(casesSheet, 0, "caseCode", "name", "description", "difficulty", "tags", "enabled", "sortOrder");
            int caseRow = 1;
            for (ExportCase c : exported.cases()) row(casesSheet, caseRow++, c.caseCode(), c.name(), c.description(),
                    c.difficulty().name(), write(c.tags()), c.enabled(), c.sortOrder());
            var turnsSheet = workbook.createSheet("Turns");
            row(turnsSheet, 0, "caseCode", "turnIndex", "question", "evaluationEnabled", "referenceAnswer",
                    "expectedAnswerBehavior", "expectedRoute", "requiredKeywords", "forbiddenKeywords", "referenceFacts", "notes");
            var sourceSheet = workbook.createSheet("ExpectedSources");
            row(sourceSheet, 0, "caseCode", "turnIndex", "documentId", "fileName", "versionPolicy", "ingestionId", "chunkIndex");
            int tr = 1; int sr = 1;
            for (ExportCase c : exported.cases()) for (TurnInput t : c.turns()) {
                row(turnsSheet, tr++, c.caseCode(), t.turnIndex(), t.question(), t.evaluationEnabled(), t.referenceAnswer(),
                        name(t.expectedAnswerBehavior()), name(t.expectedRoute()), write(t.requiredKeywords()),
                        write(t.forbiddenKeywords()), write(t.referenceFacts()), t.notes());
                if (t.expectedSources() != null) for (ExpectedSourceInput source : t.expectedSources())
                    row(sourceSheet, sr++, c.caseCode(), t.turnIndex(), source.documentId(), source.fileName(),
                            name(source.versionPolicy()), source.ingestionId(), source.chunkIndex());
            }
            var instructions = workbook.createSheet("Instructions");
            row(instructions, 0, "Field", "Rules");
            String[][] help = {{"schemaVersion", "JSON export schema version: 1"},
                    {"caseCode", "Required and unique within dataset"}, {"turnIndex", "Starts at 1 and must be continuous"},
                    {"evaluationEnabled", "False means context-only turn"}, {"expectedAnswerBehavior", "ANSWER, REFUSE, PARTIAL, CLARIFY"},
                    {"expectedRoute", "GENERAL, HISTORY, DOCUMENT, BOTH, UNCERTAIN"},
                    {"versionPolicy", "CURRENT or FIXED; FIXED requires ingestionId"},
                    {"arrays", "Encode arrays and facts as JSON text"}};
            for (int i=0;i<help.length;i++) row(instructions, i+1, (Object[]) help[i]);
            for (int i=0;i<3;i++) workbook.setSheetHidden(i, false);
            workbook.write(output);
            return output.toByteArray();
        } catch (java.io.IOException exception) {
            throw new IllegalStateException("Could not create evaluation workbook", exception);
        }
    }

    public byte[] templateWorkbook() {
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
             java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
            row(workbook.createSheet("Cases"), 0, "caseCode", "name", "description", "difficulty", "tags", "enabled", "sortOrder");
            row(workbook.createSheet("Turns"), 0, "caseCode", "turnIndex", "question", "evaluationEnabled", "referenceAnswer",
                    "expectedAnswerBehavior", "expectedRoute", "requiredKeywords", "forbiddenKeywords", "referenceFacts", "notes");
            row(workbook.createSheet("ExpectedSources"), 0, "caseCode", "turnIndex", "documentId", "fileName", "versionPolicy", "ingestionId", "chunkIndex");
            row(workbook.createSheet("Instructions"), 0, "Field", "Rules");
            workbook.write(output); return output.toByteArray();
        } catch (java.io.IOException exception) { throw new IllegalStateException("Could not create template", exception); }
    }

    public ImportPreview previewJson(long userId, String datasetId, String body, ImportStrategy strategy) {
        DatasetRow dataset = requireDataset(userId, datasetId);
        try { return preview(userId, dataset, parseExport(body), strategy); }
        catch (IllegalArgumentException invalid) { return parseFailure(dataset.revision,invalid.getMessage()); }
    }

    @Transactional
    public ImportResult importJson(long userId, String datasetId, String body, ImportStrategy strategy,
            long expectedRevision) {
        DatasetRow row = lockDataset(userId, datasetId); requireEditable(row); checkRevision(row,expectedRevision);
        ImportPreview preview = preview(userId, row, parseExport(body), strategy);
        if (preview.errorCount() > 0) throw new IllegalArgumentException("Import validation failed: " + write(preview.issues()));
        return persistImport(userId, row, parseExport(body), strategy, preview);
    }

    public ImportPreview previewWorkbook(long userId, String datasetId, byte[] bytes, ImportStrategy strategy) {
        DatasetRow dataset = requireDataset(userId, datasetId);
        try { return preview(userId, dataset, parseWorkbook(bytes), strategy); }
        catch (IllegalArgumentException invalid) { return parseFailure(dataset.revision,invalid.getMessage()); }
    }

    @Transactional
    public ImportResult importWorkbook(long userId, String datasetId, byte[] bytes, ImportStrategy strategy,
            long expectedRevision) {
        DatasetRow row = lockDataset(userId, datasetId); requireEditable(row); checkRevision(row,expectedRevision);
        EvaluationExport payload = parseWorkbook(bytes);
        ImportPreview preview = preview(userId, row, payload, strategy);
        if (preview.errorCount() > 0) throw new IllegalArgumentException("Import validation failed: " + write(preview.issues()));
        return persistImport(userId, row, payload, strategy, preview);
    }

    private ImportResult persistImport(long userId, DatasetRow row, EvaluationExport payload,
            ImportStrategy strategy, ImportPreview preview) {
        if (payload.cases().size() + scalar("SELECT COUNT(*) FROM rag_evaluation_cases WHERE dataset_id=?", row.id)
                > settings.maxCases() && strategy == ImportStrategy.ADD_ONLY)
            throw new IllegalArgumentException("Dataset case limit exceeded");
        int created = 0; int updated = 0;
        for (ExportCase item : payload.cases()) {
            String existing = findCaseIdOrNull(row.id, item.caseCode());
            if (existing != null && strategy == ImportStrategy.ADD_ONLY)
                throw new ManagementConflictException("caseCode already exists: " + item.caseCode());
            CaseInput input = new CaseInput(item.caseCode(), item.name(), item.description(), item.difficulty(),
                    item.tags(), item.enabled(), item.sortOrder(), item.turns(), row.revision);
            if (existing == null) { insertCase(row.id, input, userId); created++; }
            else {
                jdbc.update("UPDATE rag_evaluation_cases SET case_code=?,name=?,description=?,difficulty=?,tags_json=?,enabled=?,"
                                + "sort_order=?,updated_at=? WHERE case_id=?", item.caseCode().strip(), item.name(), item.description(),
                        item.difficulty().name(), write(item.tags()), item.enabled(), item.sortOrder(), now(), existing);
                jdbc.update("DELETE FROM rag_evaluation_turns WHERE case_id=?", existing);
                insertTurns(existing, row, userId, item.turns()); updated++;
            }
        }
        if (!payload.cases().isEmpty()) bumpRevision(row.id, row.revision);
        return new ImportResult(created, updated, payload.cases().isEmpty() ? row.revision : row.revision + 1);
    }

    private ImportPreview preview(long userId, DatasetRow dataset, EvaluationExport payload, ImportStrategy strategy) {
        if (strategy == null) throw new IllegalArgumentException("import strategy is required");
        List<ImportIssue> issues = new ArrayList<>();
        if (payload.schemaVersion() != 1) issues.add(issue("$.schemaVersion", "schemaVersion", "Unsupported schema version"));
        if (payload.cases().size() > settings.maxImportRows()) issues.add(issue("$.cases", "cases", "Import row limit exceeded"));
        int turns = 0; int sources=0; int newCount=0; int updateCount=0; List<String> unresolved=new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        List<String> allowedBases=knowledgeBases(dataset.id);
        for (int i=0;i<payload.cases().size();i++) {
            ExportCase c = payload.cases().get(i); String path = "$.cases["+i+"]";
            String code=c.caseCode()==null?null:c.caseCode().strip();
            if (code==null || code.isBlank()) issues.add(issue(path,"caseCode","caseCode is required"));
            if (code!=null && !seen.add(code.toLowerCase(Locale.ROOT))) issues.add(issue(path,"caseCode","Duplicate caseCode in import"));
            String existing = code==null ? null : findCaseIdOrNull(dataset.id,code);
            if (existing==null) newCount++; else if(strategy==ImportStrategy.ADD_ONLY)
                issues.add(issue(path,"caseCode","caseCode already exists in dataset")); else updateCount++;
            if(c.turns()==null || c.turns().isEmpty()) issues.add(issue(path,"turns","At least one turn is required"));
            else {
                turns+=c.turns().size();
                try {
                    CaseInput input=new CaseInput(c.caseCode(),c.name(),c.description(),c.difficulty(),c.tags(),
                            c.enabled(),c.sortOrder(),c.turns(),dataset.revision);
                    validateCaseInput(input);
                } catch(RuntimeException failure) { issues.add(issue(path,"case",failure.getMessage())); }
                boolean scored=false;
                for(int turnIndex=0;turnIndex<c.turns().size();turnIndex++) {
                    TurnInput turn=c.turns().get(turnIndex);
                    String turnPath=path+".turns["+turnIndex+"]";
                    try {
                        if(turn==null||turn.turnIndex()==null||turn.turnIndex()!=turnIndex+1)
                            throw new IllegalArgumentException("turnIndex values must be continuous starting at 1");
                        scored|=validateTurn(userId,dataset,allowedBases,turn);
                    } catch(RuntimeException failure) {
                        String field=validationField(failure.getMessage());
                        issues.add(issue(turnPath,field,failure.getMessage()));
                    }
                    if(turn!=null&&turn.expectedSources()!=null) {
                        sources+=turn.expectedSources().size();
                        if(issues.stream().anyMatch(issue->issue.location().equals(turnPath)&&"expectedSources".equals(issue.field())))
                            turn.expectedSources().stream().filter(java.util.Objects::nonNull).forEach(source->{
                                String locator=source.documentId()!=null&&!source.documentId().isBlank()
                                        ?source.documentId():source.fileName();
                                if(locator!=null&&!locator.isBlank())unresolved.add(locator);
                            });
                    }
                }
                if(!scored) issues.add(issue(path,"evaluationEnabled","At least one turn must be enabled for evaluation"));
            }
        }
        if (turns+sources > settings.maxImportRows()) issues.add(issue("$.cases", "turns", "Import row limit exceeded"));
        if (scalar("SELECT COUNT(*) FROM rag_evaluation_cases WHERE dataset_id=?",dataset.id)+newCount>settings.maxCases())
            issues.add(issue("$.cases","cases","Dataset case limit exceeded"));
        return new ImportPreview(dataset.revision,payload.cases().size(),turns,newCount,updateCount,
                (int)issues.stream().filter(i->"ERROR".equals(i.severity())).count(),
                (int)issues.stream().filter(i->"WARNING".equals(i.severity())).count(),List.copyOf(unresolved),issues);
    }

    private ImportPreview parseFailure(long revision,String message) {
        java.util.regex.Matcher rowError=java.util.regex.Pattern.compile("^(Cases|Turns|ExpectedSources) row ([0-9]+)(?: field ([A-Za-z]+))?: (.*)$")
                .matcher(message==null?"":message);
        String location="$"; String field="file"; String reason=message==null?"Import data could not be parsed":message;
        if(rowError.matches()) {
            location=rowError.group(1)+"!row["+rowError.group(2)+"]";
            if(rowError.group(3)!=null)field=rowError.group(3);
            reason=rowError.group(4);
        }
        return new ImportPreview(revision,0,0,0,0,1,0,List.of(),List.of(issue(location,field,
                reason)));
    }

    private String validationField(String message) {
        if(message==null)return "turn";
        for(String field:List.of("question","referenceAnswer","expectedAnswerBehavior","expectedRoute",
                "requiredKeywords","forbiddenKeywords","referenceFacts","expectedSources","turnIndex"))
            if(message.contains(field))return field;
        if(message.contains("source")||message.contains("document")||message.contains("ingestion")
                ||message.contains("fileName")||message.contains("chunkIndex"))return "expectedSources";
        return "turn";
    }

    private EvaluationExport parseExport(String body) {
        if (body==null || body.isBlank() || body.length()>settings.maxImportBytes())
            throw new IllegalArgumentException("JSON import body is empty or too large");
        ensureJsonDepth(body,20);
        try {
            EvaluationExport result=json.readValue(body, EvaluationExport.class);
            if(result==null||result.dataset()==null||result.cases()==null)
                throw new IllegalArgumentException("JSON import requires dataset and cases properties");
            if(result.cases().stream().anyMatch(java.util.Objects::isNull))
                throw new IllegalArgumentException("JSON import contains a null case");
            return result;
        }
        catch (RuntimeException failure) { throw new IllegalArgumentException("Invalid evaluation JSON at $: " + failure.getMessage()); }
    }

    private void ensureJsonDepth(String value,int maximum) {
        int depth=0; boolean quoted=false; boolean escaped=false;
        for(int i=0;i<value.length();i++) {
            char c=value.charAt(i);
            if(quoted) {
                if(escaped) escaped=false;
                else if(c=='\\') escaped=true;
                else if(c=='"') quoted=false;
                continue;
            }
            if(c=='"') quoted=true;
            else if(c=='{'||c=='[') {
                if(++depth>maximum) throw new IllegalArgumentException("JSON nesting exceeds the configured limit");
            } else if(c=='}'||c==']') depth--;
        }
    }

    EvaluationExport parseWorkbook(byte[] bytes) {
        if (bytes==null || bytes.length==0 || bytes.length>settings.maxImportBytes())
            throw new IllegalArgumentException("Workbook is empty or exceeds the configured size limit");
        try (var workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(bytes))) {
            if(workbook.getNumberOfSheets()!=4) throw new IllegalArgumentException("Workbook must contain exactly four sheets");
            var caseSheet=workbook.getSheet("Cases"); var turnSheet=workbook.getSheet("Turns"); var sourceSheet=workbook.getSheet("ExpectedSources");
            if(caseSheet==null||turnSheet==null||sourceSheet==null||workbook.getSheet("Instructions")==null)
                throw new IllegalArgumentException("Workbook is missing a required sheet");
            long declaredRows=(long)caseSheet.getLastRowNum()+turnSheet.getLastRowNum()+sourceSheet.getLastRowNum();
            if(declaredRows>settings.maxImportRows()+3L) throw new IllegalArgumentException("Workbook row limit exceeded");
            java.util.Map<String,ExportCaseBuilder> cases=new java.util.LinkedHashMap<>();
            for(int r=1;r<=caseSheet.getLastRowNum();r++) {
                var row=caseSheet.getRow(r); if(row==null||cell(row,0).isBlank()) continue;
                String code=cell(row,0);
                if(cases.containsKey(code)) throw new IllegalArgumentException("Cases row "+(r+1)+" field caseCode: duplicate");
                cases.put(code,new ExportCaseBuilder(code,cell(row,1),cell(row,2),difficulty(cell(row,3)),
                        readStrings(cell(row,4)),bool(cell(row,5),true),integer(cell(row,6),0)));
            }
            for(int r=1;r<=turnSheet.getLastRowNum();r++) {
                var row=turnSheet.getRow(r); if(row==null||cell(row,0).isBlank()) continue;
                String code=cell(row,0); ExportCaseBuilder c=cases.get(code);
                if(c==null) throw new IllegalArgumentException("Turns row "+(r+1)+" field caseCode: unknown caseCode");
                c.turns.add(new TurnInput(integer(cell(row,1),0),cell(row,2),bool(cell(row,3),true),cell(row,4),
                        enumValue(ExpectedAnswerBehavior.class,cell(row,5)),enumValue(ChatRoute.class,cell(row,6)),
                        readStrings(cell(row,7)),readStrings(cell(row,8)),readFacts(cell(row,9)),cell(row,10),new ArrayList<>()));
            }
            for(int r=1;r<=sourceSheet.getLastRowNum();r++) {
                var row=sourceSheet.getRow(r); if(row==null||cell(row,0).isBlank()) continue;
                ExportCaseBuilder c=cases.get(cell(row,0)); if(c==null) throw new IllegalArgumentException("ExpectedSources row "+(r+1)+": unknown caseCode");
                int ti=integer(cell(row,1),0);
                int turnPosition=-1;
                for(int index=0;index<c.turns.size();index++) if(c.turns.get(index).turnIndex()!=null
                        &&c.turns.get(index).turnIndex()==ti) { turnPosition=index; break; }
                if(turnPosition<0) throw new IllegalArgumentException("ExpectedSources row "+(r+1)+" field turnIndex: unknown turn");
                TurnInput old=c.turns.get(turnPosition); List<ExpectedSourceInput> ss=new ArrayList<>(old.expectedSources());
                ss.add(new ExpectedSourceInput(cell(row,2),cell(row,3),enumValue(VersionPolicy.class,cell(row,4)),
                        cell(row,5),nullableInteger(cell(row,6))));
                c.turns.set(turnPosition,new TurnInput(old.turnIndex(),old.question(),old.evaluationEnabled(),old.referenceAnswer(),
                        old.expectedAnswerBehavior(),old.expectedRoute(),old.requiredKeywords(),old.forbiddenKeywords(),
                        old.referenceFacts(),old.notes(),ss));
            }
            return new EvaluationExport(1,new ExportDataset("Imported","",ScopeMode.UNRESTRICTED,List.of()),
                    cases.values().stream().map(ExportCaseBuilder::build).toList());
        } catch(java.io.IOException failure) { throw new IllegalArgumentException("Invalid xlsx workbook: "+failure.getMessage()); }
    }

    private void validateCaseInput(CaseInput input) {
        required(input.caseCode(),EvaluationDatasetSettings.MAX_CASE_CODE_CHARACTERS,"caseCode");
        required(input.name(),EvaluationDatasetSettings.MAX_CASE_NAME_CHARACTERS,"name");
        optional(input.description(),EvaluationDatasetSettings.MAX_DESCRIPTION_CHARACTERS,"description");
        if(input.turns()==null||input.turns().isEmpty()||input.turns().size()>settings.maxTurnsPerCase())
            throw new IllegalArgumentException("A case must have 1 to "+settings.maxTurnsPerCase()+" turns");
        if(input.tags()!=null) distinctStrings(input.tags(),settings.maxTags(),EvaluationDatasetSettings.MAX_TAG_CHARACTERS,"tags");
    }

    private void validateTurns(long userId, DatasetRow dataset, List<TurnInput> turns, List<String> bases) {
        if(turns==null||turns.isEmpty()) throw new IllegalArgumentException("At least one turn is required");
        boolean scored=false;
        for(int i=0;i<turns.size();i++) {
            TurnInput t=turns.get(i);
            if(t==null||t.turnIndex()==null||t.turnIndex()!=i+1) throw new IllegalArgumentException("turnIndex values must be continuous starting at 1");
            scored|=validateTurn(userId,dataset,bases,t);
        }
        if(!scored) throw new IllegalArgumentException("At least one turn must be enabled for evaluation");
    }

    private boolean validateTurn(long userId, DatasetRow dataset, List<String> bases, TurnInput t) {
            if(t==null) throw new IllegalArgumentException("turn is required");
            required(t.question(),settings.maxQuestionCharacters(),"question");
            String answer=optional(t.referenceAnswer(),settings.maxReferenceAnswerCharacters(),"referenceAnswer");
            List<String> required=distinctStrings(t.requiredKeywords(),EvaluationDatasetSettings.MAX_KEYWORDS_PER_TURN,
                    EvaluationDatasetSettings.MAX_KEYWORD_CHARACTERS,"requiredKeywords");
            List<String> forbidden=distinctStrings(t.forbiddenKeywords(),EvaluationDatasetSettings.MAX_KEYWORDS_PER_TURN,
                    EvaluationDatasetSettings.MAX_KEYWORD_CHARACTERS,"forbiddenKeywords");
            Set<String> overlap=new java.util.HashSet<>(); required.forEach(k->overlap.add(k.toLowerCase(Locale.ROOT)));
            if(forbidden.stream().map(k->k.toLowerCase(Locale.ROOT)).anyMatch(overlap::contains))
                throw new IllegalArgumentException("requiredKeywords and forbiddenKeywords conflict");
            List<ReferenceFact> facts=t.referenceFacts()==null?List.of():t.referenceFacts();
            if(facts.size()>EvaluationDatasetSettings.MAX_REFERENCE_FACTS_PER_TURN)
                throw new IllegalArgumentException("referenceFacts may contain too many items");
            for(ReferenceFact fact:facts) {
                if(fact==null) throw new IllegalArgumentException("referenceFacts contains an invalid item");
                required(fact.fact(),EvaluationDatasetSettings.MAX_FACT_CHARACTERS,"referenceFacts.fact");
                optional(fact.expectedValue(),EvaluationDatasetSettings.MAX_FACT_VALUE_CHARACTERS,"referenceFacts.expectedValue");
                if(fact.expectedSupport()!=null&&!Set.of("SUPPORTED","UNSUPPORTED","UNKNOWN").contains(fact.expectedSupport()))
                    throw new IllegalArgumentException("referenceFacts.expectedSupport is invalid");
            }
            if(t.evaluationEnabled()!=null&&t.evaluationEnabled()) {
                boolean hasCriteria=answer!=null || t.expectedAnswerBehavior()!=null || !required.isEmpty()
                        || !forbidden.isEmpty() || !facts.isEmpty() || (t.expectedSources()!=null&&!t.expectedSources().isEmpty());
                if(!hasCriteria) throw new IllegalArgumentException("Scored turns require at least one evaluation criterion");
            }
            if(t.expectedAnswerBehavior()!=null&&!Set.of(ExpectedAnswerBehavior.values()).contains(t.expectedAnswerBehavior()))
                throw new IllegalArgumentException("expectedAnswerBehavior is invalid");
            if(t.expectedRoute()!=null&&!Set.of(ChatRoute.values()).contains(t.expectedRoute()))
                throw new IllegalArgumentException("expectedRoute is invalid");
            List<ExpectedSourceInput> sources=t.expectedSources()==null?List.of():t.expectedSources();
            if(dataset.scopeMode==ScopeMode.NOT_REQUIRED&&!sources.isEmpty())
                throw new IllegalArgumentException("NOT_REQUIRED datasets cannot attach expected document sources");
            if(sources.size()>EvaluationDatasetSettings.MAX_SOURCES_PER_TURN)
                throw new IllegalArgumentException("A turn has too many expected sources");
            Set<String> sourceKeys=new java.util.HashSet<>();
            for(ExpectedSourceInput source:sources) {
                DocumentSummary document=resolveSource(userId,dataset,bases,source);
                VersionPolicy policy=source.versionPolicy()==null?VersionPolicy.CURRENT:source.versionPolicy();
                String ingestion=policy==VersionPolicy.FIXED?source.ingestionId().strip():"";
                int chunk=source.chunkIndex()==null?-1:source.chunkIndex();
                String key=document.documentId()+"|"+policy.name()+"|"+ingestion+"|"+chunk;
                if(!sourceKeys.add(key)) throw new IllegalArgumentException("Duplicate expected source in turn");
            }
            return Boolean.TRUE.equals(t.evaluationEnabled());
    }

    private DocumentSummary resolveSource(long userId, DatasetRow dataset, List<String> bases, ExpectedSourceInput source) {
        if(source==null) throw new IllegalArgumentException("expected source is required");
        VersionPolicy policy=source.versionPolicy()==null?VersionPolicy.CURRENT:source.versionPolicy();
        DocumentSummary document;
        if(source.documentId()!=null&&!source.documentId().isBlank()) {
            document=access.requireReadDocument(userId,source.documentId());
        } else if(source.fileName()!=null&&!source.fileName().isBlank()) {
            List<String> readableBases=access.readableBaseIds(userId);
            if(dataset.scopeMode==ScopeMode.SPECIFIC)
                readableBases=knowledgeBases(dataset.id).stream().filter(readableBases::contains).toList();
            List<DocumentSummary> matches=documents.findByExactFileName(source.fileName().strip(),2,
                    access.readableDocumentIds(userId),readableBases);
            if(matches.size()!=1) throw new IllegalArgumentException(matches.isEmpty()
                    ? "Expected source fileName was not found in the readable scope"
                    : "Expected source fileName is ambiguous in the readable scope");
            document=matches.get(0);
        } else throw new IllegalArgumentException("documentId or fileName is required for each expected source");
        if(dataset.scopeMode==ScopeMode.SPECIFIC&&!bases.contains(document.knowledgeBaseId()))
            throw new AccessDeniedException();
        String ingestion=source.ingestionId();
        if(policy==VersionPolicy.FIXED) {
            if(ingestion==null||ingestion.isBlank()) throw new IllegalArgumentException("FIXED source requires ingestionId");
            try { ingestion=UUID.fromString(ingestion.strip()).toString(); }
            catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("ingestionId must be a UUID"); }
            List<IngestionRow> found=jdbc.query("SELECT status,chunk_count FROM rag_ingestions WHERE document_id=? AND ingestion_id=?",
                    (rs,n)->new IngestionRow(rs.getString(1),rs.getInt(2)),document.documentId(),ingestion);
            if(found.isEmpty()||!"COMPLETED".equals(found.get(0).status))
                throw new IllegalArgumentException("Fixed ingestion is not available for this document");
            int count=found.get(0).chunkCount;
            if(source.chunkIndex()!=null&&(source.chunkIndex()<0||source.chunkIndex()>=count))
                throw new IllegalArgumentException("chunkIndex is outside the selected ingestion");
        } else {
            if(ingestion!=null&&!ingestion.isBlank()||source.chunkIndex()!=null)
                throw new IllegalArgumentException("CURRENT sources cannot specify ingestionId or chunkIndex");
        }
        return document;
    }

    private void insertCase(String datasetId, CaseInput input, long userId) {
        String id=UUID.randomUUID().toString(); Timestamp timestamp=now();
        try {
            jdbc.update("INSERT INTO rag_evaluation_cases (case_id,dataset_id,case_code,name,description,difficulty,"
                            +"tags_json,enabled,sort_order,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                    id,datasetId,input.caseCode().strip(),required(input.name(),EvaluationDatasetSettings.MAX_CASE_NAME_CHARACTERS,"name"),optional(input.description(),EvaluationDatasetSettings.MAX_DESCRIPTION_CHARACTERS,"description"),
                    (input.difficulty()==null?Difficulty.MEDIUM:input.difficulty()).name(),write(distinctStrings(input.tags(),settings.maxTags(),EvaluationDatasetSettings.MAX_TAG_CHARACTERS,"tags")),
                    input.enabled()==null||input.enabled(),input.sortOrder()==null?0:input.sortOrder(),timestamp,timestamp);
        } catch(DuplicateKeyException duplicate) { throw new ManagementConflictException("caseCode already exists in this dataset"); }
        insertTurns(id,requireDataset(userId,datasetId),userId,input.turns());
    }

    private void insertTurns(String caseId,DatasetRow dataset,long userId,List<TurnInput> turns) {
        Timestamp timestamp=now();
        for(int i=0;i<turns.size();i++) {
            TurnInput t=turns.get(i); String turnId=UUID.randomUUID().toString();
            jdbc.update("INSERT INTO rag_evaluation_turns (turn_id,case_id,turn_index,question,evaluation_enabled,"
                            +"reference_answer,expected_answer_behavior,expected_route,required_keywords_json,"
                            +"forbidden_keywords_json,reference_facts_json,notes,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    turnId,caseId,i+1,required(t.question(),settings.maxQuestionCharacters(),"question"),
                    t.evaluationEnabled()==null||t.evaluationEnabled(),optional(t.referenceAnswer(),settings.maxReferenceAnswerCharacters(),"referenceAnswer"),
                    name(t.expectedAnswerBehavior()),name(t.expectedRoute()),write(distinctStrings(t.requiredKeywords(),
                            EvaluationDatasetSettings.MAX_KEYWORDS_PER_TURN,EvaluationDatasetSettings.MAX_KEYWORD_CHARACTERS,"requiredKeywords")),
                    write(distinctStrings(t.forbiddenKeywords(),EvaluationDatasetSettings.MAX_KEYWORDS_PER_TURN,
                            EvaluationDatasetSettings.MAX_KEYWORD_CHARACTERS,"forbiddenKeywords")),write(t.referenceFacts()==null?List.of():t.referenceFacts()),
                    optional(t.notes(),EvaluationDatasetSettings.MAX_DESCRIPTION_CHARACTERS,"notes"),timestamp,timestamp);
            List<ExpectedSourceInput> sources=t.expectedSources()==null?List.of():t.expectedSources();
            for(ExpectedSourceInput s:sources) {
                DocumentSummary doc=resolveSource(userId,dataset,knowledgeBases(dataset.id),s);
                VersionPolicy policy=s.versionPolicy()==null?VersionPolicy.CURRENT:s.versionPolicy();
                String fixedIngestion=policy==VersionPolicy.FIXED?UUID.fromString(s.ingestionId().strip()).toString():null;
                jdbc.update("INSERT INTO rag_evaluation_expected_sources (source_id,turn_id,document_id,file_name_snapshot,"
                        +"version_policy,ingestion_id,chunk_index,source_version_key,source_chunk_key,created_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
                        UUID.randomUUID().toString(),turnId,doc.documentId(),doc.fileName(),policy.name(),
                        fixedIngestion,s.chunkIndex(),fixedIngestion==null?"":fixedIngestion,
                        s.chunkIndex()==null?-1:s.chunkIndex(),timestamp);
            }
        }
    }

    private TurnInput toInput(TurnView t) {
        List<ExpectedSourceInput> sources=t.expectedSources().stream().filter(ExpectedSourceView::available).map(s->new ExpectedSourceInput(s.documentId(),
                s.fileNameSnapshot(),s.versionPolicy(),s.ingestionId(),s.chunkIndex())).toList();
        return new TurnInput(t.turnIndex(),t.question(),t.evaluationEnabled(),t.referenceAnswer(),t.expectedAnswerBehavior(),
                t.expectedRoute(),t.requiredKeywords(),t.forbiddenKeywords(),t.referenceFacts(),t.notes(),sources);
    }

    private DatasetRow lockDataset(long userId,String id) {
        DatasetRow row=requireDataset(userId,id,true); return row;
    }
    private DatasetRow requireDataset(long userId,String id) { return requireDataset(userId,id,false); }
    private DatasetRow requireDataset(long userId,String id,boolean lock) {
        AuthUser user=activeUser(userId);
        String sql="SELECT dataset_id,name,description,department_id,owner_id,scope_mode,status,revision,created_at,updated_at "
                +"FROM rag_evaluation_datasets WHERE dataset_id=?"+(lock?" FOR UPDATE":"");
        DatasetRow row;
        try { row=jdbc.queryForObject(sql,(rs,n)->mapDataset(rs),id); }
        catch(org.springframework.dao.EmptyResultDataAccessException missing) { throw new DocumentNotFoundException("Evaluation dataset not found"); }
        authorizeDepartment(user,row.departmentId);
        return row;
    }
    private void authorizeDepartment(AuthUser user,String departmentId) {
        if(user.isAdmin())return;
        if(departmentId==null||user.departmentId()==null||!departmentId.equals(user.departmentId()))throw new AccessDeniedException();
    }
    private AuthUser activeUser(long userId) {
        AuthUser user=users.findById(userId).orElseThrow(AccessDeniedException::new);
        if(!user.isActive()||!"INTERNAL".equals(user.accountSource()))throw new AccessDeniedException();
        if(!user.isAdmin()&&user.departmentId()==null)throw new AccessDeniedException();
        return user;
    }
    private DatasetRow mapDataset(ResultSet rs)throws SQLException {
        return new DatasetRow(rs.getString("dataset_id"),rs.getString("name"),rs.getString("description"),
                rs.getString("department_id"),rs.getLong("owner_id"),ScopeMode.valueOf(rs.getString("scope_mode")),
                DatasetStatus.valueOf(rs.getString("status")),rs.getLong("revision"),instant(rs,"created_at"),instant(rs,"updated_at"));
    }
    private DatasetView dataset(long userId,String id) { DatasetRow row=requireDataset(userId,id);return view(row,knowledgeBases(id),counts(id)); }
    private DatasetView view(DatasetRow r,List<String> bases,Counts c) {
        return new DatasetView(r.id,r.name,r.description,r.departmentId,r.ownerId,r.scopeMode,r.status,r.revision,bases,
                c.cases,c.enabled,c.turns,r.createdAt,r.updatedAt);
    }
    private List<String> knowledgeBases(String id) {
        return jdbc.queryForList("SELECT knowledge_base_id FROM rag_evaluation_dataset_knowledge_bases WHERE dataset_id=? ORDER BY knowledge_base_id",
                String.class,id);
    }
    private Counts counts(String id) {
        return jdbc.queryForObject("SELECT (SELECT COUNT(*) FROM rag_evaluation_cases WHERE dataset_id=?) cases,"
                +"(SELECT COUNT(*) FROM rag_evaluation_cases WHERE dataset_id=? AND enabled=1) enabled,"
                +"(SELECT COUNT(*) FROM rag_evaluation_turns t JOIN rag_evaluation_cases c ON c.case_id=t.case_id WHERE c.dataset_id=?) turns",
                (rs,n)->new Counts(rs.getLong("cases"),rs.getLong("enabled"),rs.getLong("turns")),id,id,id);
    }
    private void replaceKnowledgeBases(String id,List<String>bases,Timestamp timestamp) {
        jdbc.update("DELETE FROM rag_evaluation_dataset_knowledge_bases WHERE dataset_id=?",id);
        for(String base:bases)jdbc.update("INSERT INTO rag_evaluation_dataset_knowledge_bases(dataset_id,knowledge_base_id,created_at) VALUES(?,?,?)",id,base,timestamp);
    }
    private List<String> validateKnowledgeBases(long userId,ScopeMode mode,List<String> ids) {
        List<String> values=distinctIds(ids);
        if(mode==ScopeMode.SPECIFIC&&values.isEmpty())throw new IllegalArgumentException("SPECIFIC scope requires knowledgeBaseIds");
        if(mode!=ScopeMode.SPECIFIC&&!values.isEmpty())throw new IllegalArgumentException("knowledgeBaseIds are allowed only for SPECIFIC scope");
        for(String base:values)access.requireReadBase(userId,base);
        return values;
    }
    private void requireEditable(DatasetRow r) { if(r.status==DatasetStatus.ARCHIVED)throw new ManagementConflictException("Archived datasets are read-only; restore before editing"); }
    private void checkRevision(DatasetRow row,long expected) { if(row.revision!=expected)throw new ManagementConflictException("Dataset revision conflict; reload the dataset and retry"); }
    private void bumpRevision(String datasetId,long expected) {
        int count=jdbc.update("UPDATE rag_evaluation_datasets SET revision=revision+1,updated_at=? WHERE dataset_id=? AND revision=?",now(),datasetId,expected);
        if(count!=1)throw new ManagementConflictException("Dataset revision conflict; reload the dataset and retry");
    }
    private void validateExecutableDataset(String id) {
        Long count=jdbc.queryForObject("SELECT COUNT(*) FROM rag_evaluation_cases c WHERE c.dataset_id=? AND c.enabled=1 AND EXISTS "
                +"(SELECT 1 FROM rag_evaluation_turns t WHERE t.case_id=c.case_id AND t.evaluation_enabled=1 AND "
                +"(t.expected_answer_behavior IS NOT NULL OR t.reference_answer IS NOT NULL OR JSON_LENGTH(t.required_keywords_json)>0 "
                +"OR JSON_LENGTH(t.forbidden_keywords_json)>0 OR JSON_LENGTH(t.reference_facts_json)>0 OR EXISTS "
                +"(SELECT 1 FROM rag_evaluation_expected_sources s WHERE s.turn_id=t.turn_id))))",Long.class,id);
        if(count==null||count==0)throw new ManagementConflictException("An active dataset needs at least one enabled executable case");
    }
    private long scalar(String sql,Object arg) { Long value=jdbc.queryForObject(sql,Long.class,arg);return value==null?0:value; }

    private CaseRow requireCase(long userId,String datasetId,String caseId) {
        requireDataset(userId,datasetId);
        try{return jdbc.queryForObject("SELECT case_id,dataset_id,case_code,name,description,difficulty,tags_json,enabled,sort_order,created_at,updated_at "
                +"FROM rag_evaluation_cases WHERE case_id=? AND dataset_id=?",(rs,n)->new CaseRow(rs.getString("case_id"),rs.getString("dataset_id"),
                rs.getString("case_code"),rs.getString("name"),rs.getString("description"),Difficulty.valueOf(rs.getString("difficulty")),
                rs.getString("tags_json"),rs.getBoolean("enabled"),rs.getInt("sort_order"),instant(rs,"created_at"),instant(rs,"updated_at")),caseId,datasetId);}
        catch(org.springframework.dao.EmptyResultDataAccessException missing){throw new DocumentNotFoundException("Evaluation case not found");}
    }
    private List<String> caseIds(String datasetId) { return jdbc.queryForList("SELECT case_id FROM rag_evaluation_cases WHERE dataset_id=? ORDER BY sort_order,case_code",String.class,datasetId); }
    private String findCaseId(String dataset,String code) { String value=findCaseIdOrNull(dataset,code);if(value==null)throw new IllegalStateException("Inserted case was not found");return value; }
    private String findCaseIdOrNull(String dataset,String code) {
        List<String> ids=jdbc.queryForList("SELECT case_id FROM rag_evaluation_cases WHERE dataset_id=? AND case_code=?",String.class,dataset,code);
        return ids.isEmpty()?null:ids.get(0);
    }
    private void requireAllCases(String dataset,List<String> ids) {
        if(ids.size()!=jdbc.queryForObject("SELECT COUNT(*) FROM rag_evaluation_cases WHERE dataset_id=? AND case_id IN ("+marks(ids.size())+")",Long.class,prepend(dataset,ids)))
            throw new DocumentNotFoundException("One or more evaluation cases are unavailable");
    }
    private List<ExpectedSourceView> sources(long userId,String turnId) {
        return jdbc.query("SELECT source_id,document_id,file_name_snapshot,version_policy,ingestion_id,chunk_index FROM rag_evaluation_expected_sources WHERE turn_id=? ORDER BY created_at,source_id",
                (rs,n)->{
                    String documentId=rs.getString("document_id"); boolean available=false; String reason="DOCUMENT_UNAVAILABLE";
                    DocumentSummary readableDocument=null;
                    try { readableDocument=access.requireReadDocument(userId,documentId); }
                    catch(AccessDeniedException|DocumentNotFoundException|KnowledgeBaseNotFoundException ignored) { }
                    String ingestion=rs.getString("ingestion_id");
                    if(readableDocument!=null) {
                        String policy=rs.getString("version_policy");
                        if("CURRENT".equals(policy)) available="COMPLETED".equals(readableDocument.status())
                                &&readableDocument.currentIngestionId()!=null;
                        else available=isCompletedIngestion(documentId,ingestion);
                        if(!available)reason="DOCUMENT_VERSION_UNAVAILABLE"; else reason=null;
                    }
                    Integer chunk=(Integer)rs.getObject("chunk_index");
                    boolean visible=readableDocument!=null;
                    return new ExpectedSourceView(rs.getString("source_id"),visible?documentId:null,
                            visible?rs.getString("file_name_snapshot"):null,
                            VersionPolicy.valueOf(rs.getString("version_policy")),visible?ingestion:null,
                            visible?chunk:null,available,reason);
                },turnId);
    }
    private DatasetRow findDatasetByCase(String caseId) {
        return jdbc.queryForObject("SELECT d.dataset_id,d.name,d.description,d.department_id,d.owner_id,d.scope_mode,d.status,d.revision,d.created_at,d.updated_at "
                +"FROM rag_evaluation_datasets d JOIN rag_evaluation_cases c ON d.dataset_id=c.dataset_id WHERE c.case_id=?",
                (rs,n)->mapDataset(rs),caseId);
    }
    private long unavailableSourceCount(long userId,String datasetId) {
        List<String> turnIds=jdbc.queryForList("SELECT t.turn_id FROM rag_evaluation_turns t JOIN rag_evaluation_cases c "
                +"ON c.case_id=t.case_id WHERE c.dataset_id=? AND EXISTS "
                +"(SELECT 1 FROM rag_evaluation_expected_sources s WHERE s.turn_id=t.turn_id)",String.class,datasetId);
        return turnIds.stream().flatMap(id->sources(userId,id).stream()).filter(source->!source.available()).count();
    }

    private boolean canReadDocument(long userId,String id) {
        try { access.requireReadDocument(userId,id); return true; }
        catch(AccessDeniedException|DocumentNotFoundException|KnowledgeBaseNotFoundException denied){return false;}
    }
    private boolean isCompletedIngestion(String documentId,String ingestionId) {
        Long count=jdbc.queryForObject("SELECT COUNT(*) FROM rag_ingestions WHERE document_id=? AND ingestion_id=? AND status='COMPLETED'",
                Long.class,documentId,ingestionId);
        return count!=null&&count>0;
    }
    private List<String> distinctStrings(List<String> values,int maximum,int maxLength,String field) {
        if(values==null)return List.of(); if(values.size()>maximum)throw new IllegalArgumentException(field+" has too many values");
        LinkedHashSet<String> result=new LinkedHashSet<>();
        for(String value:values){if(value==null||value.isBlank()||value.strip().length()>maxLength)throw new IllegalArgumentException(field+" contains an invalid value");result.add(value.strip());}
        return List.copyOf(result);
    }
    private List<String> distinctIds(List<String> values) {
        if(values==null)return List.of(); LinkedHashSet<String> result=new LinkedHashSet<>();
        for(String value:values){if(value==null)throw new IllegalArgumentException("ID is required");try{result.add(UUID.fromString(value).toString());}catch(IllegalArgumentException failure){throw new IllegalArgumentException("ID must be a UUID");}}
        return List.copyOf(result);
    }
    private String required(String value,int max,String field) { if(value==null||value.isBlank()||value.strip().length()>max)throw new IllegalArgumentException(field+" must contain 1 to "+max+" characters");return value.strip(); }
    private String optional(String value,int max,String field) { if(value==null)return "";if(value.length()>max)throw new IllegalArgumentException(field+" must not exceed "+max+" characters");return value.strip(); }
    private String write(Object value) { return json.writeValueAsString(value); }
    private List<String> readStrings(String value) { return value==null||value.isBlank()?List.of():json.readValue(value,json.getTypeFactory().constructCollectionType(List.class,String.class)); }
    private List<ReferenceFact> readFacts(String value) { return value==null||value.isBlank()?List.of():json.readValue(value,json.getTypeFactory().constructCollectionType(List.class,ReferenceFact.class)); }
    private static <E extends Enum<E>> E enumValue(Class<E> type,String value) { return value==null||value.isBlank()?null:Enum.valueOf(type,value); }
    private static String name(Enum<?> value) { return value==null?null:value.name(); }
    private static List<String> enumNames(Class<? extends Enum<?>> type) { return java.util.Arrays.stream(type.getEnumConstants()).map(Enum::name).toList(); }
    private static Timestamp now() { return Timestamp.from(Instant.now()); }
    private static Instant instant(ResultSet rs,String field)throws SQLException { Timestamp value=rs.getTimestamp(field);return value==null?null:value.toInstant(); }
    private static void validatePage(int page,int size) {
        if(page<0||size<1||size>EvaluationDatasetSettings.MAX_PAGE_SIZE)
            throw new IllegalArgumentException("page must be non-negative and size must be between 1 and the configured maximum");
    }
    private static void nullableTwice(List<Object> args,Object value){args.add(value);args.add(value);}
    private static void nullableFour(List<Object> args,Object value){args.add(value);args.add(value);args.add(value);args.add(value);}
    private static String marks(int count){if(count<1)throw new IllegalArgumentException("at least one ID is required");return String.join(",",java.util.Collections.nCopies(count,"?"));}
    private static Object[] prepend(Object first,List<?> rest){List<Object> values=new ArrayList<>();values.add(first);values.addAll(rest);return values.toArray();}
    private static Object[] prepend(Object first,Object second,Object third,List<?> rest){List<Object> values=new ArrayList<>();values.add(first);values.add(second);values.add(third);values.addAll(rest);return values.toArray();}
    private static String preview(String value){return value==null?"":value.length()<=180?value:value.substring(0,180);}
    private static Difficulty difficulty(String value){return enumValue(Difficulty.class,value);}
    private static boolean bool(String value,boolean fallback){return value==null||value.isBlank()?fallback:Boolean.parseBoolean(value);}
    private static int integer(String value,int fallback){try{return Integer.parseInt(value);}catch(Exception ignored){return fallback;}}
    private static Integer nullableInteger(String value){try{return Integer.valueOf(value);}catch(Exception ignored){return null;}}
    private static String cell(org.apache.poi.ss.usermodel.Row row,int index){var cell=row.getCell(index);return cell==null?"":new org.apache.poi.ss.usermodel.DataFormatter().formatCellValue(cell).strip();}
    private static void row(org.apache.poi.ss.usermodel.Sheet sheet,int index,Object... values){var row=sheet.createRow(index);for(int i=0;i<values.length;i++){var cell=row.createCell(i);Object value=values[i];String text=value==null?"":value instanceof Enum<?> e?e.name():String.valueOf(value);if(!(value instanceof Number)&&!text.isEmpty()&&(text.startsWith("=")||text.startsWith("+")||text.startsWith("-")||text.startsWith("@")))text="'"+text;cell.setCellValue(text);}}
    private ImportIssue issue(String path,String field,String reason){return new ImportIssue(path,field,reason,"ERROR");}

    private record Counts(long cases,long enabled,long turns){}
    private record DatasetListRow(DatasetRow dataset, Counts counts){}
    private record DatasetRow(String id,String name,String description,String departmentId,long ownerId,ScopeMode scopeMode,
            DatasetStatus status,long revision,Instant createdAt,Instant updatedAt){}
    private record CaseRow(String id,String datasetId,String caseCode,String name,String description,Difficulty difficulty,
            String tagsJson,boolean enabled,int sortOrder,Instant createdAt,Instant updatedAt){}
    private record IngestionRow(String status,int chunkCount){}
    private static final class ExportCaseBuilder {
        final String code,name,description; final Difficulty difficulty; final List<String> tags; final boolean enabled; final int sort;
        final List<TurnInput> turns=new ArrayList<>();
        ExportCaseBuilder(String code,String name,String description,Difficulty difficulty,List<String>tags,boolean enabled,int sort){
            this.code=code;this.name=name;this.description=description;this.difficulty=difficulty==null?Difficulty.MEDIUM:difficulty;this.tags=tags;this.enabled=enabled;this.sort=sort;}
        ExportCase build(){return new ExportCase(code,name,description,difficulty,tags,enabled,sort,List.copyOf(turns));}
    }
}
