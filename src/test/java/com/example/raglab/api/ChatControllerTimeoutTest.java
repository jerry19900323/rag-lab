package com.example.raglab.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.raglab.application.AuthUser;
import com.example.raglab.application.ChatRequest;
import com.example.raglab.application.ChatService;
import com.example.raglab.application.ChatTraceService;
import com.example.raglab.application.ConversationHistoryService;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@WebMvcTest(value = ChatController.class, properties = {
        "rag.chat.timeout.sse-container=800ms",
        "rag.chat.timeout.execution=350ms",
        "rag.chat.timeout.model-call=200ms",
        "rag.chat.timeout.heartbeat=40ms"
})
@Import({ApiExceptionHandler.class, ChatRequestExecutor.class, ChatTimeoutSettings.class,
        ChatExecutionScheduler.class})
class ChatControllerTimeoutTest {
    @Autowired private MockMvc mockMvc;
    @MockitoBean private ChatService service;
    @MockitoBean private ConversationHistoryService history;
    @MockitoBean private ChatTraceService traces;

    @Test
    void sendsCommentHeartbeatsDuringLongPreparationAndStillCompletesNormally() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            Consumer<Map<String, Object>> progress = invocation.getArgument(4);
            Consumer<String> token = invocation.getArgument(3);
            progress.accept(Map.of("requestId", "heartbeat-test", "step", "routing"));
            if (!release.await(250, TimeUnit.MILLISECONDS)) throw new IllegalStateException("test release timed out");
            token.accept("answer");
            return null;
        }).when(service).stream(any(ChatRequest.class), eq(7L), any(), any(), any());
        new Thread(() -> {
            try { Thread.sleep(120); } catch (InterruptedException exception) { Thread.currentThread().interrupt(); }
            release.countDown();
        }).start();

        MvcResult initial = beginStream();
        String body = dispatch(initial);

        org.assertj.core.api.Assertions.assertThat(body).contains(":heartbeat", "event:token", "event:done")
                .doesNotContain("event:error");
    }

    @Test
    void applicationDeadlineCancelsWorkAndSendsAnExplicitErrorEvent() throws Exception {
        CountDownLatch interrupted = new CountDownLatch(1);
        doAnswer(invocation -> {
            Consumer<Map<String, Object>> progress = invocation.getArgument(4);
            progress.accept(Map.of("requestId", "timeout-test", "step", "document_selection"));
            try {
                new CountDownLatch(1).await();
                return null;
            } catch (InterruptedException exception) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
                throw new IllegalStateException("cancelled", exception);
            }
        }).when(service).stream(any(ChatRequest.class), eq(7L), any(), any(), any());

        MvcResult initial = beginStream();
        String body = dispatch(initial);

        org.assertj.core.api.Assertions.assertThat(body).contains("event:error", "APPLICATION_TIMEOUT")
                .doesNotContain("event:done");
        org.assertj.core.api.Assertions.assertThat(interrupted.await(1, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void timeoutDuringAnswerStreamingPreservesPartialTextAndDoesNotSendDone() throws Exception {
        CountDownLatch interrupted = new CountDownLatch(1);
        doAnswer(invocation -> {
            Consumer<Map<String, Object>> progress = invocation.getArgument(4);
            Consumer<String> token = invocation.getArgument(3);
            progress.accept(Map.of("requestId", "partial-timeout-test", "step", "final_answer_model_call"));
            token.accept("partial answer");
            try {
                new CountDownLatch(1).await();
                return null;
            } catch (InterruptedException exception) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
                throw new IllegalStateException("cancelled", exception);
            }
        }).when(service).stream(any(ChatRequest.class), eq(7L), any(), any(), any());

        MvcResult initial = beginStream();
        String body = dispatch(initial);

        org.assertj.core.api.Assertions.assertThat(body).contains("partial answer", "event:error",
                "APPLICATION_TIMEOUT").doesNotContain("event:done");
        org.assertj.core.api.Assertions.assertThat(interrupted.await(1, TimeUnit.SECONDS)).isTrue();
    }

    private MvcResult beginStream() throws Exception {
        return mockMvc.perform(post("/api/chat/ask/stream").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"document question\"}")
                        .requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE,
                                new AuthUser(7L, "user", "hash", "User", "ACTIVE", "USER")))
                .andExpect(request().asyncStarted()).andReturn();
    }

    private String dispatch(MvcResult initial) throws Exception {
        initial.getAsyncResult(1500);
        return mockMvc.perform(asyncDispatch(initial)).andExpect(status().isOk()).andExpect(content()
                        .contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andReturn().getResponse().getContentAsString();
    }
}
