package com.example.raglab.api;

import com.example.raglab.application.ChatService;
import com.example.raglab.application.SearchTestRequest;
import com.example.raglab.application.SearchTestResult;
import com.example.raglab.application.AuthUser;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/search")
public class SearchTestController {
    private final ChatService chat;
    public SearchTestController(ChatService chat) { this.chat = chat; }

    @PostMapping("/test")
    public SearchTestResult test(@RequestBody SearchTestRequest request, HttpServletRequest httpRequest) {
        AuthUser user = (AuthUser) httpRequest.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE);
        if (user == null) throw new IllegalStateException("Authenticated user is required");
        return chat.testSearch(request, user.userId());
    }
}
