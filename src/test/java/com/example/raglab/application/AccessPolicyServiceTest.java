package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class AccessPolicyServiceTest {
    private static final String ADMIN = "00000000-0000-0000-0000-000000000001";
    private static final String DEV = "00000000-0000-0000-0000-000000000002";
    private static final String OPS = "00000000-0000-0000-0000-000000000003";
    private final UserAccountStore users = mock(UserAccountStore.class);
    private final DepartmentService departments = mock(DepartmentService.class);
    private final KnowledgeBaseService bases = mock(KnowledgeBaseService.class);
    private final DocumentMetadataQuery documents = mock(DocumentMetadataQuery.class);
    private final AccessPolicyService access = new AccessPolicyService(users, departments, bases, documents);

    @Test
    void companyRulesAndDepartmentGrantsUseCurrentInternalIdentity() {
        when(departments.list()).thenReturn(List.of(department(ADMIN, "ACTIVE"),
                department(DEV, "ACTIVE"), department(OPS, "ACTIVE")));
        when(bases.list()).thenReturn(List.of(
                base("policy", true, false, List.of(), List.of(ADMIN)),
                base("api", false, false, List.of(DEV, OPS), List.of(DEV)),
                base("legacy", true, true, List.of(), List.of())));
        when(users.findById(1)).thenReturn(Optional.of(user(1, ADMIN, "ACTIVE")));
        when(users.findById(2)).thenReturn(Optional.of(user(2, DEV, "ACTIVE")));
        when(users.findById(3)).thenReturn(Optional.of(user(3, OPS, "ACTIVE")));
        when(users.findById(4)).thenReturn(Optional.of(user(4, null, "ACTIVE")));

        assertThat(access.readableBaseIds(1)).containsExactly("policy");
        assertThat(access.maintainableBaseIds(1)).containsExactly("policy");
        assertThat(access.readableBaseIds(2)).containsExactly("policy", "api");
        assertThat(access.maintainableBaseIds(2)).containsExactly("api");
        assertThat(access.readableBaseIds(3)).containsExactly("policy", "api");
        assertThat(access.maintainableBaseIds(3)).isEmpty();
        assertThat(access.readableBaseIds(4)).containsExactly("policy");
        assertThat(access.maintainableBaseIds(4)).isEmpty();
    }

    @Test
    void administratorCanReadAndMaintainEveryBaseWithoutDepartment() {
        when(users.findById(10)).thenReturn(Optional.of(new AuthUser(10, "admin", "hash", "Admin",
                "ACTIVE", "ADMIN", null, "INTERNAL")));
        KnowledgeBase privateBase = base("private", false, false, List.of(), List.of());
        KnowledgeBase reviewBase = base("review", false, true, List.of(), List.of());
        when(bases.list()).thenReturn(List.of(privateBase, reviewBase));
        when(bases.get("private")).thenReturn(privateBase);
        when(bases.get("review")).thenReturn(reviewBase);

        assertThat(access.readableBaseIds(10)).containsExactly("private", "review");
        assertThat(access.maintainableBaseIds(10)).containsExactly("private", "review");
        access.requireReadBase(10, "review");
        access.requireMaintainBase(10, "review");
        access.requireMaintainBase(10, "private");
    }

    @Test
    void disabledAdministratorCannotUseAdminBypass() {
        when(users.findById(10)).thenReturn(Optional.of(new AuthUser(10, "admin", "hash", "Admin",
                "DISABLED", "ADMIN", null, "INTERNAL")));
        assertThatThrownBy(() -> access.maintainableBaseIds(10)).isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void transferDisableAndGrantRevocationChangeTheNextCheck() {
        when(users.findById(2)).thenReturn(Optional.of(user(2, DEV, "ACTIVE")),
                Optional.of(user(2, ADMIN, "ACTIVE")), Optional.of(user(2, ADMIN, "DISABLED")));
        when(departments.list()).thenReturn(List.of(department(ADMIN, "ACTIVE"), department(DEV, "ACTIVE")));
        when(bases.list()).thenReturn(List.of(base("api", false, false, List.of(DEV), List.of())));

        assertThat(access.readableBaseIds(2)).containsExactly("api");
        assertThat(access.readableBaseIds(2)).isEmpty();
        assertThatThrownBy(() -> access.readableBaseIds(2)).isInstanceOf(AccessDeniedException.class);

        when(users.findById(5)).thenReturn(Optional.of(user(5, DEV, "ACTIVE")));
        when(departments.list()).thenReturn(List.of(department(DEV, "DISABLED")));
        assertThat(access.readableBaseIds(5)).isEmpty();
        when(departments.list()).thenReturn(List.of(department(DEV, "ACTIVE")));
        when(bases.list()).thenReturn(List.of(base("api", false, false, List.of(), List.of())));
        assertThat(access.readableBaseIds(5)).isEmpty();
    }

    @Test
    void explicitDocumentCannotExpandAuthorizedScope() {
        when(users.findById(2)).thenReturn(Optional.of(user(2, DEV, "ACTIVE")));
        when(departments.list()).thenReturn(List.of(department(DEV, "ACTIVE")));
        when(bases.list()).thenReturn(List.of(base("api", false, false, List.of(DEV), List.of()),
                base("secret", false, false, List.of(ADMIN), List.of())));
        when(bases.documentIds("api")).thenReturn(List.of("visible"));
        when(documents.findDocument("visible")).thenReturn(Optional.of(document("visible", "api")));
        when(documents.findDocument("hidden")).thenReturn(Optional.of(document("hidden", "secret")));
        when(bases.get("api")).thenReturn(base("api", false, false, List.of(DEV), List.of()));
        when(bases.get("secret")).thenReturn(base("secret", false, false, List.of(ADMIN), List.of()));
        DocumentScopeService scopes = new DocumentScopeService(bases, documents, access);

        assertThat(scopes.resolve(2, null, null, null)).containsExactly("visible");
        assertThat(scopes.resolve(2, "api", null, List.of())).isEmpty();
        assertThatThrownBy(() -> scopes.resolve(2, null, "hidden", null))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> scopes.resolve(2, "secret", null, null))
                .isInstanceOf(AccessDeniedException.class);
    }

    private AuthUser user(long id, String departmentId, String status) {
        return new AuthUser(id, "user" + id, "hash", "User", status, "USER",
                departmentId, "INTERNAL");
    }

    private DepartmentService.Department department(String id, String status) {
        return new DepartmentService.Department(id, id, status, Instant.EPOCH, Instant.EPOCH);
    }

    private KnowledgeBase base(String id, boolean company, boolean legacy,
            List<String> readers, List<String> maintainers) {
        return new KnowledgeBase(id, id, Instant.EPOCH, Instant.EPOCH, "", company, legacy,
                readers, maintainers);
    }

    private DocumentSummary document(String id, String baseId) {
        return new DocumentSummary(id, id, "TEXT", "hash", 5, 1, "ing", "COMPLETED",
                Instant.EPOCH, Instant.EPOCH, "", "GENERATED", "FULL", baseId);
    }
}
