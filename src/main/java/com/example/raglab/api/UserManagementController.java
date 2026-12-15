package com.example.raglab.api;

import com.example.raglab.application.AdminRequiredException;
import com.example.raglab.application.AuthUser;
import com.example.raglab.application.UserManagementService;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/users")
public class UserManagementController {
    private final UserManagementService users;
    public UserManagementController(UserManagementService users) { this.users = users; }

    @GetMapping
    public List<UserManagementService.ManagedUser> list(HttpServletRequest request) {
        requireAdmin(request);
        return users.list();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public UserManagementService.ManagedUser create(@RequestBody CreateUser body, HttpServletRequest request) {
        requireAdmin(request);
        return users.create(body.username(), body.displayName(), body.password(), body.role(), body.departmentId());
    }

    @PutMapping("/{userId}")
    public UserManagementService.ManagedUser update(@PathVariable long userId, @RequestBody UpdateUser body,
            HttpServletRequest request) {
        requireAdmin(request);
        return users.update(userId, body.displayName(), body.role());
    }

    @PutMapping("/{userId}/status")
    public UserManagementService.ManagedUser status(@PathVariable long userId, @RequestBody Status body,
            HttpServletRequest request) {
        requireAdmin(request);
        return users.status(userId, body.status());
    }

    @PutMapping("/{userId}/department")
    public UserManagementService.ManagedUser department(@PathVariable long userId,
            @RequestBody DepartmentAssignment body, HttpServletRequest request) {
        requireAdmin(request);
        return users.department(userId, body.departmentId());
    }

    @PostMapping("/{userId}/password/reset")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void resetPassword(@PathVariable long userId, @RequestBody PasswordReset body,
            HttpServletRequest request) {
        requireAdmin(request);
        users.resetPassword(userId, body.password());
    }

    private void requireAdmin(HttpServletRequest request) {
        AuthUser user = (AuthUser) request.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE);
        if (user == null || !user.isAdmin()) throw new AdminRequiredException();
    }

    public record CreateUser(String username, String displayName, String password,
            String role, String departmentId) {}
    public record UpdateUser(String displayName, String role) {}
    public record Status(String status) {}
    public record DepartmentAssignment(String departmentId) {}
    public record PasswordReset(String password) {}
}
