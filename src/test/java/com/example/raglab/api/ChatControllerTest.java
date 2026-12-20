package com.example.raglab.api;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;

import com.example.raglab.application.AuthUser;
import com.example.raglab.application.ChatService;
import com.example.raglab.application.ChatTraceService;
import com.example.raglab.application.ConversationHistoryService;
import com.example.raglab.application.PagedResult;
import com.example.raglab.application.ChatRequest;
import com.example.raglab.application.ChatCompletionException;
import com.example.raglab.application.DocumentMetadataQuery;
import com.example.raglab.application.ChunkSearchHit;
import com.example.raglab.application.HistoricalSource;
import com.example.raglab.application.DocumentSummary;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import java.util.Map;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(ChatController.class)
@Import({ApiExceptionHandler.class, ChatRequestExecutor.class, ChatTimeoutSettings.class,
        ChatExecutionScheduler.class})
class ChatControllerTest {
    @Autowired private MockMvc mockMvc;
    @MockitoBean private ChatService service;
    @MockitoBean private ConversationHistoryService history;
    @MockitoBean private ChatTraceService traces;
    @MockitoBean private DocumentMetadataQuery documents;

    @Test
    void pagesCompletedMessagesForTheAuthenticatedUser() throws Exception {
        when(history.page(7L, "conversation-1", 1, 2)).thenReturn(PagedResult.of(
                List.of(new ConversationHistoryService.Turn("third question", "third answer")), 1, 2, 3));

        mockMvc.perform(get("/api/chat/conversations/conversation-1/messages/page?page=1&size=2")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(3))
                .andExpect(jsonPath("$.items[0].question").value("third question"));
        verify(history).page(7L, "conversation-1", 1, 2);
    }

    @Test
    void pagesConversationsWithQuestionPreviews() throws Exception {
        when(history.pageConversations(7L, 0, 20)).thenReturn(PagedResult.of(List.of(
                new ConversationHistoryService.ConversationView("conversation-1",
                        "2026-12-12T10:00:00Z", "First question", "Latest question")), 0, 20, 1));

        mockMvc.perform(get("/api/chat/conversations/page")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].title").value("First question"))
                .andExpect(jsonPath("$.items[0].lastQuestion").value("Latest question"));
        verify(history).pageConversations(7L, 0, 20);
    }

    @Test
    void pagesNewestMessagesWithoutChangingDefaultOrder() throws Exception {
        when(history.page(7L, "conversation-1", 0, 2, true)).thenReturn(PagedResult.of(
                List.of(new ConversationHistoryService.Turn("newest", "answer")), 0, 2, 3));

        mockMvc.perform(get("/api/chat/conversations/conversation-1/messages/page"
                        + "?page=0&size=2&order=newest")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].question").value("newest"));
        verify(history).page(7L, "conversation-1", 0, 2, true);
    }

    @Test
    void rejectsUnsupportedMessageOrder() throws Exception {
        mockMvc.perform(get("/api/chat/conversations/conversation-1/messages/page?order=random")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isBadRequest());
    }

    @Test
    void pagesExecutionTracesForTheAuthenticatedUser() throws Exception {
        when(traces.page(7L, "conversation-1", 0, 20))
                .thenReturn(PagedResult.of(List.of(), 0, 20, 0));

        mockMvc.perform(get("/api/chat/conversations/conversation-1/traces")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
        verify(traces).page(7L, "conversation-1", 0, 20);
    }

    @Test
    void streamsAnswerAndNormalDoneEvent() throws Exception {
        doAnswer(invocation -> {
            Consumer<Map<String, Object>> progress = invocation.getArgument(4);
            Consumer<String> token = invocation.getArgument(3);
            progress.accept(Map.of("requestId", "test-request", "step", "started"));
            token.accept("Hello");
            return null;
        }).when(service).stream(any(ChatRequest.class), eq(7L), any(), any(), any());

        var initial = mockMvc.perform(post("/api/chat/ask/stream")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"hello\"}")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(initial))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("event:token")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Hello")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("event:done")));
    }

    @Test
    void streamsSourcesBeforeTokensAndRetainsTheirIndexMapping() throws Exception {
        ChunkSearchHit source = new ChunkSearchHit("doc", "ing-old", "manual.pdf", "PDF", 2,
                "original", 0, 8, List.of(), 1.0);
        doAnswer(invocation -> {
            Consumer<List<ChunkSearchHit>> onSources = invocation.getArgument(2);
            Consumer<String> onToken = invocation.getArgument(3);
            onSources.accept(List.of(source));
            onToken.accept("answer [1]");
            return null;
        }).when(service).stream(any(ChatRequest.class), eq(7L), any(), any(), any());
        var initial = mockMvc.perform(post("/api/chat/ask/stream")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"question\"}")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(request().asyncStarted()).andReturn();
        String body = mockMvc.perform(asyncDispatch(initial)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(body.indexOf("event:sources"))
                .isLessThan(body.indexOf("event:token"));
        org.assertj.core.api.Assertions.assertThat(body).contains("ing-old", "answer [1]", "event:done");
    }

    @Test
    void deletedDocumentMakesHistoricalCitationUnavailableWithoutSubstitutingNewGeneration() throws Exception {
        ChunkSearchHit source = new ChunkSearchHit("deleted", "ing-old", "old.pdf", "PDF", 2,
                "old original", 0, 12, List.of(), 1.0);
        when(history.page(7L, "conversation-1", 0, 20)).thenReturn(PagedResult.of(List.of(
                new ConversationHistoryService.Turn("question", "answer [1]", List.of(
                        new HistoricalSource(1, true, null, source)))), 0, 20, 1));
        mockMvc.perform(get("/api/chat/conversations/conversation-1/messages/page")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].sources[0].number").value(1))
                .andExpect(jsonPath("$.items[0].sources[0].available").value(false))
                .andExpect(jsonPath("$.items[0].sources[0].reason").value("DOCUMENT_UNAVAILABLE"))
                .andExpect(jsonPath("$.items[0].sources[0].source").value(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    void survivingDocumentKeepsHistoricalSourceFromOldGeneration() throws Exception {
        ChunkSearchHit source = new ChunkSearchHit("doc", "ing-old", "old.pdf", "PDF", 2,
                "original old text", 0, 17, List.of(), 1.0);
        when(documents.findDocument("doc")).thenReturn(java.util.Optional.of(new DocumentSummary(
                "doc", "new.pdf", "PDF", "hash", 20, 1, "ing-new", "COMPLETED",
                java.time.Instant.EPOCH, java.time.Instant.EPOCH)));
        when(history.page(7L, "conversation-1", 0, 20)).thenReturn(PagedResult.of(List.of(
                new ConversationHistoryService.Turn("question", "answer [1]", List.of(
                        new HistoricalSource(1, true, null, source)))), 0, 20, 1));
        mockMvc.perform(get("/api/chat/conversations/conversation-1/messages/page")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].sources[0].available").value(true))
                .andExpect(jsonPath("$.items[0].sources[0].source.ingestionId").value("ing-old"))
                .andExpect(jsonPath("$.items[0].sources[0].source.content").value("original old text"));
    }

    @Test
    void sendsErrorEventWhenChatPreparationFailsWhileStreamIsWritable() throws Exception {
        doThrow(new ChatCompletionException("Document candidate check failed"))
                .when(service).stream(any(ChatRequest.class), eq(7L), any(), any(), any());

        var initial = mockMvc.perform(post("/api/chat/ask/stream")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"document question\"}")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(initial))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("event:error")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Document candidate check failed")))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("event:done"))));
    }

    @Test
    void invalidScopeFailsBeforeSseHeadersAreCommitted() throws Exception {
        doThrow(new IllegalArgumentException("document scope is outside the selected knowledge base"))
                .when(service).validateScope(any(ChatRequest.class), org.mockito.ArgumentMatchers.anyLong());
        mockMvc.perform(post("/api/chat/ask/stream")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"question\"}")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE, user()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(
                        "document scope is outside the selected knowledge base"));
    }

    private AuthUser user() {
        return new AuthUser(7L, "user", "hash", "User", "ACTIVE", "USER");
    }
}
