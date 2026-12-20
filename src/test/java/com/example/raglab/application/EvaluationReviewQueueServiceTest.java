package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class EvaluationReviewQueueServiceTest {
    private final JdbcTemplate jdbc = org.mockito.Mockito.mock(JdbcTemplate.class);
    private final UserAccountStore users = org.mockito.Mockito.mock(UserAccountStore.class);
    private final AccessPolicyService access = org.mockito.Mockito.mock(AccessPolicyService.class);
    private final EvaluationReviewQueueService service = new EvaluationReviewQueueService(jdbc, users, access);

    @Test
    void listPagesAcrossTasksAndAppliesInstitutionAndQueueFiltersInSql() {
        when(users.findById(7L)).thenReturn(java.util.Optional.of(user(7L, "dept-a", "USER")));
        when(access.readableDocumentIds(7L)).thenReturn(List.of());
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(Object[].class))).thenReturn(0L);
        List<String> statements = new ArrayList<>();
        doAnswer(invocation -> { statements.add(invocation.getArgument(0)); return List.of(); })
                .when(jdbc).query(anyString(), any(RowMapper.class), any(Object[].class));

        PagedResult<Map<String, Object>> result = service.list(7L,
                new EvaluationReviewQueueService.ReviewQueueFilter("ds", "task", "policy", "PENDING",
                        "missing", "LLM_JUDGE", "ANSWER_CORRECTNESS", "CASE-1", "question", null, null),
                2, 10, "caseCode");

        assertThat(result.items()).isEmpty();
        assertThat(result.page()).isEqualTo(2);
        assertThat(result.totalElements()).isZero();
        assertThat(statements).singleElement().satisfies(sql -> {
            assertThat(sql).contains("t.institution_id=?", "t.dataset_id=?", "t.task_id=?",
                    "t.evaluation_policy_id=?", "rv.review_id IS NULL", "cs.case_code=?",
                    "JSON_SEARCH", "ORDER BY cs.case_code ASC,r.turn_index ASC,r.turn_result_id ASC");
        });
    }

    @Test
    void statsReturnsReviewStateCountsForAuthorizedFilter() {
        when(users.findById(8L)).thenReturn(java.util.Optional.of(user(8L, "dept-b", "USER")));
        when(jdbc.queryForObject(anyString(), any(RowMapper.class), any(Object[].class)))
                .thenReturn(Map.of("total", 9L, "pending", 5L, "reviewed", 4L, "passed", 3L, "failed", 1L));

        Map<String, Long> stats = service.stats(8L,
                new EvaluationReviewQueueService.ReviewQueueFilter(null, null, null, null,
                        null, null, null, null, null, null, null));

        assertThat(stats).containsEntry("pending", 5L).containsEntry("reviewed", 4L)
                .containsEntry("passed", 3L).containsEntry("failed", 1L);
    }

    @Test
    void reviewedFilterSelectsExistingHumanReviewWithoutChangingMachineStatus() {
        when(users.findById(10L)).thenReturn(java.util.Optional.of(user(10L, "dept-c", "USER")));
        when(access.readableDocumentIds(10L)).thenReturn(List.of());
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(Object[].class))).thenReturn(0L);
        List<String> statements = new ArrayList<>();
        doAnswer(invocation -> { statements.add(invocation.getArgument(0)); return List.of(); })
                .when(jdbc).query(anyString(), any(RowMapper.class), any(Object[].class));

        service.list(10L, new EvaluationReviewQueueService.ReviewQueueFilter(null, null, null, "REVIEWED",
                null, null, null, null, null, null, null), 0, 20, "createdAt");

        assertThat(statements).singleElement().satisfies(sql -> {
            assertThat(sql).contains("r.scoring_status='REVIEW_REQUIRED'", "rv.review_id IS NOT NULL");
            assertThat(sql).doesNotContain("UPDATE rag_evaluation_turn_results");
        });
    }

    @Test
    void inactiveOrUnknownUserCannotQueryQueue() {
        when(users.findById(9L)).thenReturn(java.util.Optional.empty());
        assertThatThrownBy(() -> service.list(9L, null, 0, 20, "createdAt"))
                .isInstanceOf(AccessDeniedException.class);
        verify(jdbc, never()).queryForObject(anyString(), eq(Long.class), any(Object[].class));
    }

    private AuthUser user(long id, String departmentId, String role) {
        return new AuthUser(id, "reviewer", "", "Reviewer", "ACTIVE", role, departmentId, "INTERNAL");
    }
}
