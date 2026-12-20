package com.example.raglab.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.example.raglab.application.AuthUser;
import com.example.raglab.application.DepartmentService;
import com.example.raglab.application.UserManagementService;
import com.example.raglab.application.ManagementConflictException;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest({UserManagementController.class, DepartmentController.class})
@Import(ApiExceptionHandler.class)
class OrganizationManagementControllerTest {
    @Autowired MockMvc mvc;
    @MockitoBean UserManagementService users;
    @MockitoBean DepartmentService departments;

    @Test
    void administratorCreatesUsersAndNoPasswordAppearsInResponse() throws Exception {
        var created = new UserManagementService.ManagedUser(2, "dev", "Developer", "ACTIVE", "USER",
                null, "INTERNAL", Instant.EPOCH, Instant.EPOCH);
        when(users.create("dev", "Developer", "long-password-123", "USER", null)).thenReturn(created);
        mvc.perform(post("/api/admin/users").contentType("application/json")
                        .content("{\"username\":\"dev\",\"displayName\":\"Developer\","
                                + "\"password\":\"long-password-123\",\"role\":\"USER\"}")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, admin()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.userId").value(2))
                .andExpect(jsonPath("$.password").doesNotExist())
                .andExpect(jsonPath("$.passwordHash").doesNotExist());
    }

    @Test
    void nonAdministratorCannotManageUsersDepartmentsOrGrants() throws Exception {
        mvc.perform(get("/api/admin/users")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isForbidden());
        mvc.perform(put("/api/departments/dep").contentType("application/json")
                        .content("{\"name\":\"研发部\",\"status\":\"ACTIVE\"}")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isForbidden());
        verify(users, never()).list();
        verify(departments, never()).update(any(), any(), any());
    }

    @Test
    void departmentListIncludesInactiveForManagementDisplay() throws Exception {
        when(departments.list()).thenReturn(List.of(new DepartmentService.Department(
                "dep", "研发部", "DISABLED", Instant.EPOCH, Instant.EPOCH)));
        mvc.perform(get("/api/departments")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("DISABLED"));
    }

    @Test
    void departmentDeletionRequiresAdminAndReportsBindings() throws Exception {
        mvc.perform(delete("/api/departments/dep")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isForbidden());
        verify(departments, never()).delete("dep");

        doThrow(new ManagementConflictException("First unassign or reassign the users"))
                .when(departments).delete("dep");
        mvc.perform(delete("/api/departments/dep")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, admin()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("First unassign or reassign the users"));
    }

    private AuthUser admin() { return new AuthUser(1, "admin", "hash", "Admin", "ACTIVE", "ADMIN"); }
    private AuthUser user() { return new AuthUser(2, "dev", "hash", "Developer", "ACTIVE", "USER"); }
}
