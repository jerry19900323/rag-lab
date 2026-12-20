package com.example.raglab.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Provides a permission-scoped queue over the existing evaluation result and review records. */
@Service
public class EvaluationReviewQueueService {
    private static final String LATEST_REVIEW_JOIN = " LEFT JOIN rag_evaluation_reviews rv ON rv.review_id="
            + "(SELECT r2.review_id FROM rag_evaluation_reviews r2 WHERE r2.turn_result_id=r.turn_result_id "
            + "ORDER BY r2.created_at DESC,r2.review_id DESC LIMIT 1) ";

    private final JdbcTemplate jdbc;
    private final UserAccountStore users;
    private final AccessPolicyService access;
    private final JsonMapper json = new JsonMapper();

    public EvaluationReviewQueueService(JdbcTemplate jdbc, UserAccountStore users, AccessPolicyService access) {
        this.jdbc = jdbc;
        this.users = users;
        this.access = access;
    }

    public PagedResult<Map<String, Object>> list(long userId, ReviewQueueFilter filter,
            int page, int size, String sort) {
        validatePage(page, size);
        AuthUser user = activeUser(userId);
        Query query = query(user, filter);
        long total = jdbc.queryForObject("SELECT COUNT(*)" + query.fromWhere(), Long.class,
                query.parameters().toArray());
        String order = switch (sort == null ? "createdAt" : sort) {
            case "caseCode" -> "cs.case_code ASC,r.turn_index ASC,r.turn_result_id ASC";
            case "scoringStatus" -> "r.scoring_status ASC,r.started_at DESC,r.turn_result_id DESC";
            case "createdAt" -> "r.started_at DESC,r.turn_result_id DESC";
            default -> throw new IllegalArgumentException("Unsupported review queue sort");
        };
        List<Object> args = new ArrayList<>(query.parameters());
        args.add(size);
        args.add((long) page * size);
        List<Map<String, Object>> items = jdbc.query("SELECT t.task_id,t.task_name,t.dataset_id,"
                + "t.dataset_name_snapshot,cs.original_case_id,cs.case_code,cs.name AS case_name,"
                + "r.turn_result_id,r.turn_index,r.scoring_status,r.rule_score,r.actual_answer,"
                + "r.actual_context_sources_json,r.scoring_details_json,r.trace_summary_json,r.started_at,rv.outcome AS review_outcome,"
                + "rv.reviewer_id,rv.created_at AS reviewed_at,"
                + "ts.snapshot_json,JSON_UNQUOTE(JSON_EXTRACT(ts.snapshot_json,'$.question')) AS question,"
                + "JSON_UNQUOTE(JSON_EXTRACT(ts.snapshot_json,'$.referenceAnswer')) AS reference_answer "
                + query.fromWhere() + " ORDER BY " + order + " LIMIT ? OFFSET ?",
                (rs, row) -> mapRow(rs), args.toArray());
        java.util.Set<String> readable = new java.util.HashSet<>(access.readableDocumentIds(userId));
        for (Map<String, Object> item : items) {
            @SuppressWarnings("unchecked")
            java.util.Set<String> sources = (java.util.Set<String>) item.remove("_sourceDocumentIds");
            if (sources != null && !readable.containsAll(sources)) {
                item.put("actualAnswerPreview", null);
                item.put("referenceAnswerPreview", null);
                item.put("contentRedacted", true);
                item.put("redactionReason", "DOCUMENT_ACCESS_REVOKED");
            } else item.put("contentRedacted", false);
        }
        return PagedResult.of(items, page, size, total);
    }

    public Map<String, Long> stats(long userId, ReviewQueueFilter filter) {
        AuthUser user = activeUser(userId);
        Query query = query(user, filter);
        return jdbc.queryForObject("SELECT COUNT(*) AS total_count,"
                + "SUM(CASE WHEN rv.review_id IS NULL THEN 1 ELSE 0 END) AS pending_count,"
                + "SUM(CASE WHEN rv.review_id IS NOT NULL THEN 1 ELSE 0 END) AS reviewed_count,"
                + "SUM(CASE WHEN rv.outcome='PASS' THEN 1 ELSE 0 END) AS review_pass_count,"
                + "SUM(CASE WHEN rv.outcome='FAIL' THEN 1 ELSE 0 END) AS review_fail_count"
                + query.fromWhere(), (rs, row) -> Map.of("total", number(rs, "total_count"),
                        "pending", number(rs, "pending_count"), "reviewed", number(rs, "reviewed_count"),
                        "passed", number(rs, "review_pass_count"), "failed", number(rs, "review_fail_count")),
                query.parameters().toArray());
    }

    private Query query(AuthUser user, ReviewQueueFilter filter) {
        ReviewQueueFilter safe = filter == null ? new ReviewQueueFilter(null, null, null, null,
                null, null, null, null, null, null, null) : filter;
        StringBuilder sql = new StringBuilder(" FROM rag_evaluation_turn_results r "
                + "JOIN rag_evaluation_tasks t ON t.task_id=r.task_id "
                + "JOIN rag_evaluation_turn_snapshots ts ON ts.turn_snapshot_id=r.turn_snapshot_id "
                + "JOIN rag_evaluation_case_snapshots cs ON cs.case_snapshot_id=ts.case_snapshot_id ");
        sql.append(LATEST_REVIEW_JOIN);
        List<Object> args = new ArrayList<>();
        sql.append(" WHERE r.scoring_status='REVIEW_REQUIRED'");
        if (!user.isAdmin()) {
            if (user.departmentId() == null) sql.append(" AND 1=0");
            else { sql.append(" AND t.institution_id=?"); args.add(user.departmentId()); }
        }
        exact(sql, args, "t.dataset_id", safe.datasetId());
        exact(sql, args, "t.task_id", safe.taskId());
        exact(sql, args, "t.evaluation_policy_id", safe.policyId());
        exact(sql, args, "cs.case_code", safe.caseCode());
        if (safe.reviewStatus() != null && !safe.reviewStatus().equalsIgnoreCase("ALL")) {
            switch (safe.reviewStatus().toUpperCase(java.util.Locale.ROOT)) {
                case "PENDING" -> sql.append(" AND rv.review_id IS NULL");
                case "REVIEWED" -> sql.append(" AND rv.review_id IS NOT NULL");
                case "PASS" -> sql.append(" AND rv.outcome='PASS'");
                case "FAIL" -> sql.append(" AND rv.outcome='FAIL'");
                default -> throw new IllegalArgumentException("reviewStatus must be PENDING, REVIEWED, PASS, FAIL, or ALL");
            }
        }
        if (safe.reviewReason() != null && !safe.reviewReason().isBlank()) {
            sql.append(" AND (JSON_SEARCH(r.scoring_details_json,'one',?,'\\\\','$[*].reason') IS NOT NULL "
                    + "OR JSON_SEARCH(r.trace_summary_json,'one',?,'\\\\',"
                    + "'$.evaluationAggregation.dimensionDiagnostics[*].reason') IS NOT NULL)");
            args.add(safe.reviewReason().strip()); args.add(safe.reviewReason().strip());
        }
        jsonSearch(sql, args, safe.evaluatorCode(), "$.evaluationAggregation.dimensionDiagnostics[*].evaluatorCode");
        jsonSearch(sql, args, safe.dimensionCode(), "$.evaluationAggregation.dimensionDiagnostics[*].dimensionCode");
        if (safe.questionKeyword() != null && !safe.questionKeyword().isBlank()) {
            sql.append(" AND JSON_UNQUOTE(JSON_EXTRACT(ts.snapshot_json,'$.question')) LIKE ?");
            args.add("%" + escapeLike(safe.questionKeyword().strip()) + "%");
        }
        if (safe.from() != null) { sql.append(" AND r.started_at>=?"); args.add(Timestamp.from(safe.from())); }
        if (safe.to() != null) { sql.append(" AND r.started_at<?"); args.add(Timestamp.from(safe.to())); }
        if (safe.from() != null && safe.to() != null && !safe.from().isBefore(safe.to()))
            throw new IllegalArgumentException("from must be before to");
        return new Query(sql.toString(), args);
    }

    private Map<String, Object> mapRow(ResultSet rs) throws SQLException {
        String reviewOutcome = rs.getString("review_outcome");
        String scoringStatus = rs.getString("scoring_status");
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("taskId", rs.getString("task_id")); item.put("taskName", rs.getString("task_name"));
        item.put("datasetId", rs.getString("dataset_id")); item.put("datasetName", rs.getString("dataset_name_snapshot"));
        item.put("caseId", rs.getString("original_case_id")); item.put("caseCode", rs.getString("case_code"));
        item.put("caseName", rs.getString("case_name")); item.put("turnResultId", rs.getString("turn_result_id"));
        item.put("turnIndex", rs.getInt("turn_index")); item.put("questionPreview", preview(rs.getString("question"), 240));
        item.put("actualAnswerPreview", preview(rs.getString("actual_answer"), 320));
        item.put("referenceAnswerPreview", preview(rs.getString("reference_answer"), 320));
        item.put("scoringStatus", scoringStatus);
        item.put("reviewStatus", reviewOutcome == null ? "PENDING" : reviewOutcome);
        item.put("reviewReasons", reasons(rs.getString("scoring_details_json"), rs.getString("trace_summary_json")));
        item.put("originalScore", rs.getObject("rule_score")); item.put("latestReviewDecision", reviewOutcome);
        item.put("reviewedBy", rs.getObject("reviewer_id")); item.put("reviewedAt", instant(rs, "reviewed_at"));
        item.put("createdAt", instant(rs, "started_at"));
        item.put("finalDecision", reviewOutcome == null ? scoringStatus : reviewOutcome);
        item.put("_sourceDocumentIds", sourceDocumentIds(rs.getString("snapshot_json"),
                rs.getString("actual_context_sources_json")));
        return item;
    }

    private java.util.Set<String> sourceDocumentIds(String snapshotJson, String actualContextJson) {
        java.util.Set<String> ids = new java.util.LinkedHashSet<>();
        try {
            Map<String, Object> snapshot = json.readValue(snapshotJson, new TypeReference<>() {});
            Object expected = snapshot.get("expectedSources");
            if (expected instanceof List<?> rows) for (Object row : rows)
                if (row instanceof Map<?, ?> source && source.get("documentId") != null)
                    ids.add(String.valueOf(source.get("documentId")));
        } catch (RuntimeException ignored) { }
        try {
            List<Map<String, Object>> actual = json.readValue(actualContextJson, new TypeReference<>() {});
            for (Map<String, Object> source : actual)
                if (source.get("documentId") != null) ids.add(String.valueOf(source.get("documentId")));
        } catch (RuntimeException ignored) { }
        return ids;
    }

    private List<String> reasons(String rulesJson, String traceJson) {
        List<String> result = new ArrayList<>();
        try {
            List<Map<String, Object>> rules = json.readValue(rulesJson, new TypeReference<>() {});
            for (Map<String, Object> rule : rules) {
                if ("REVIEW_REQUIRED".equals(String.valueOf(rule.get("result"))) && rule.get("reason") != null)
                    addReason(result, String.valueOf(rule.get("reason")));
            }
        } catch (RuntimeException ignored) { }
        try {
            Map<String, Object> trace = json.readValue(traceJson, new TypeReference<>() {});
            Object aggregate = trace.get("evaluationAggregation");
            if (aggregate instanceof Map<?, ?> map && map.get("dimensionDiagnostics") instanceof List<?> rows)
                for (Object row : rows) if (row instanceof Map<?, ?> dimension
                        && dimension.get("reason") != null && dimension.get("status") != null
                        && "REVIEW_REQUIRED".equals(String.valueOf(dimension.get("status"))))
                    addReason(result, String.valueOf(dimension.get("reason")));
        } catch (RuntimeException ignored) { }
        return result.stream().filter(value -> !value.isBlank()).distinct().limit(20).toList();
    }

    private void addReason(List<String> result, String reason) {
        String value = reason.strip();
        if (value.length() > 240) value = value.substring(0, 240) + "…";
        if (!value.isBlank()) result.add(value);
    }

    private AuthUser activeUser(long userId) {
        AuthUser user = users.findById(userId).orElseThrow(AccessDeniedException::new);
        if (!user.isActive() || !"INTERNAL".equals(user.accountSource())) throw new AccessDeniedException();
        return user;
    }
    private void exact(StringBuilder sql, List<Object> args, String column, String value) {
        if (value != null && !value.isBlank()) { sql.append(" AND ").append(column).append("=?"); args.add(value.strip()); }
    }
    private void jsonSearch(StringBuilder sql, List<Object> args, String value, String path) {
        if (value != null && !value.isBlank()) { sql.append(" AND JSON_SEARCH(r.trace_summary_json,'one',?,'\\\\','")
                .append(path).append("') IS NOT NULL"); args.add(value.strip()); }
    }
    private String escapeLike(String value) { return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_"); }
    private String preview(String value, int maximum) {
        if (value == null) return null;
        String normalized = value.strip();
        return normalized.length() <= maximum ? normalized : normalized.substring(0, maximum) + "…";
    }
    private Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column); return value == null ? null : value.toInstant();
    }
    private long number(ResultSet rs, String name) throws SQLException { long value = rs.getLong(name); return rs.wasNull() ? 0 : value; }
    private void validatePage(int page, int size) {
        if (page < 0 || size < 1 || size > 100) throw new IllegalArgumentException("page and size are outside supported range");
    }

    public record ReviewQueueFilter(String datasetId, String taskId, String policyId, String reviewStatus,
            String reviewReason, String evaluatorCode, String dimensionCode, String caseCode,
            String questionKeyword, Instant from, Instant to) {}
    private record Query(String fromWhere, List<Object> parameters) {}
}
