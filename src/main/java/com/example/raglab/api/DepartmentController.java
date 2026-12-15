package com.example.raglab.api;

import com.example.raglab.application.AdminRequiredException;
import com.example.raglab.application.AuthUser;
import com.example.raglab.application.DepartmentService;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/departments")
public class DepartmentController {
    private final DepartmentService departments;
    public DepartmentController(DepartmentService departments) { this.departments = departments; }

    @GetMapping
    public List<DepartmentService.Department> list() { return departments.list(); }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public DepartmentService.Department create(@RequestBody CreateDepartment body, HttpServletRequest request) {
        requireAdmin(request);
        return departments.create(body.name());
    }

    @PutMapping("/{departmentId}")
    public DepartmentService.Department update(@PathVariable String departmentId,
            @RequestBody UpdateDepartment body, HttpServletRequest request) {
        requireAdmin(request);
        return departments.update(departmentId, body.name(), body.status());
    }

    @DeleteMapping("/{departmentId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String departmentId, HttpServletRequest request) {
        requireAdmin(request);
        departments.delete(departmentId);
    }

    private void requireAdmin(HttpServletRequest request) {
        AuthUser user = (AuthUser) request.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE);
        if (user == null || !user.isAdmin()) throw new AdminRequiredException();
    }

    public record CreateDepartment(String name) {}
    public record UpdateDepartment(String name, String status) {}
}
