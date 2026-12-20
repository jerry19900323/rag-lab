package com.example.raglab.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.raglab.application.AuthUser;
import com.example.raglab.application.ChatCompletionClient;
import com.example.raglab.application.ChatMode;
import com.example.raglab.application.ChatRequest;
import com.example.raglab.application.ChatRoute;
import com.example.raglab.application.ChatRoutingDecision;
import com.example.raglab.application.ChatService;
import com.example.raglab.application.ChatTraceService;
import com.example.raglab.application.ChunkSearchService;
import com.example.raglab.application.ConversationHistoryService;
import com.example.raglab.application.DocumentMetadataQuery;
import com.example.raglab.application.MetadataFieldRegistry;
import com.example.raglab.application.ModelPurpose;
import com.example.raglab.application.ModelSelectionResolver;
import com.example.raglab.application.ResolvedModel;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import com.example.raglab.infrastructure.elasticsearch.ElasticsearchChunkSearch;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;

class ChatConversationContinuityTest {
    private static final String CONVERSATION = "352a9772-b1c3-4ae3-bcf9-f7e30505a154";
    private static final String OTHER_CONVERSATION = "2ce251b9-7be1-413d-b5a5-e25e8c245a15";

    @Test
    void controllerAndServiceReuseOneConversationAcrossFourSyncAndSseTurns() throws Exception {
        Fixture fixture = new Fixture();
        MockMvc mvc = fixture.mvc();

        mvc.perform(fixture.sync("first", CONVERSATION, 7L)).andReturn();
        mvc.perform(fixture.sync("second", CONVERSATION, 7L)).andReturn();
        fixture.completeSse(mvc, fixture.stream("third", CONVERSATION, 7L));
        fixture.completeSse(mvc, fixture.stream("fourth", CONVERSATION, 7L));

        assertThat(fixture.routeHistorySizes).containsExactly(0, 1, 2, 3);
        assertThat(fixture.traces).hasSize(4);
        assertThat(fixture.traces).allSatisfy(trace -> {
            Map<String, Object> loaded = trace.steps().stream()
                    .filter(step -> "history_loaded".equals(step.get("step"))).findFirst().orElseThrow();
            assertThat(loaded).containsEntry("storedTurnCount", fixture.traces.indexOf(trace))
                    .containsEntry("loadedTurnCount", fixture.traces.indexOf(trace));
            Map<String, Object> saved = trace.steps().stream()
                    .filter(step -> "conversation_saved".equals(step.get("step"))).findFirst().orElseThrow();
            assertThat(saved).containsEntry("historySaveSuccess", true)
                    .containsEntry("requestConversationIdFingerprint", loaded.get("requestConversationIdFingerprint"))
                    .containsEntry("resolvedConversationIdFingerprint", loaded.get("resolvedConversationIdFingerprint"))
                    .containsEntry("userIdFingerprint", loaded.get("userIdFingerprint"));
        });
        String fingerprint = (String) loadedStep(fixture.traces.get(0)).get("conversationKeyFingerprint");
        assertThat(fixture.traces).allSatisfy(trace -> assertThat(
                loadedStep(trace).get("conversationKeyFingerprint")).isEqualTo(fingerprint));
    }

    private Map<String, Object> loadedStep(ChatTraceService.Trace trace) {
        return trace.steps().stream().filter(step -> "history_loaded".equals(step.get("step")))
                .findFirst().orElseThrow();
    }

    @Test
    void userAndConversationBoundariesRemainIsolatedThroughControllerAndService() throws Exception {
        Fixture fixture = new Fixture();
        MockMvc mvc = fixture.mvc();
        mvc.perform(fixture.sync("user one", CONVERSATION, 7L));
        mvc.perform(fixture.sync("other user", CONVERSATION, 8L));
        mvc.perform(fixture.sync("other conversation", OTHER_CONVERSATION, 7L));

        assertThat(fixture.routeHistorySizes).containsExactly(0, 0, 0);
        assertThat(fixture.userIds).containsExactly(7L, 8L, 7L);
    }

    private static final class Fixture {
        private final ChunkSearchService search = mock(ChunkSearchService.class);
        private final ModelSelectionResolver models = mock(ModelSelectionResolver.class);
        private final ChatCompletionClient completion = mock(ChatCompletionClient.class);
        private final ConversationHistoryService history = mock(ConversationHistoryService.class);
        private final DocumentMetadataQuery documents = mock(DocumentMetadataQuery.class);
        private final ChatTraceService traceStore = mock(ChatTraceService.class);
        private final ElasticsearchChunkSearch profileSearch = mock(ElasticsearchChunkSearch.class);
        private final Map<String, List<ConversationHistoryService.Turn>> turns = new ConcurrentHashMap<>();
        private final List<Integer> routeHistorySizes = new CopyOnWriteArrayList<>();
        private final List<Long> userIds = new CopyOnWriteArrayList<>();
        private final List<ChatTraceService.Trace> traces = new CopyOnWriteArrayList<>();
        private final ResolvedModel model = new ResolvedModel(ModelPurpose.CHAT,
                com.example.raglab.application.ModelProvider.CLOUDFLARE, "test-model", "secret", "account", null);
        private final ChatService service;

        private Fixture() {
            when(models.resolve(any(ModelPurpose.class))).thenReturn(Optional.of(model));
            when(history.recent(anyLong(), org.mockito.ArgumentMatchers.nullable(String.class)))
                    .thenAnswer(call -> current(call.getArgument(0), call.getArgument(1)));
            when(history.totalTurns(anyLong(), org.mockito.ArgumentMatchers.nullable(String.class)))
                    .thenAnswer(call -> (long) current(call.getArgument(0), call.getArgument(1)).size());
            doAnswer(call -> {
                long user = call.getArgument(0);
                String conversation = call.getArgument(1);
                List<ConversationHistoryService.Turn> values = conversation(user, conversation);
                values.add(new ConversationHistoryService.Turn(call.getArgument(3), call.getArgument(4)));
                return null;
            }).when(history).append(anyLong(), org.mockito.ArgumentMatchers.nullable(String.class),
                    anyString(), anyString(), anyString(), anyList());
            doAnswer(call -> {
                userIds.add(call.getArgument(0));
                traces.add(call.getArgument(2));
                return null;
            }).when(traceStore).save(anyLong(), org.mockito.ArgumentMatchers.nullable(String.class), any());
            when(completion.route(eq(model), anyString(), anyList())).thenAnswer(call -> {
                List<ConversationHistoryService.Turn> recent = call.getArgument(2);
                routeHistorySizes.add(recent.size());
                return new ChatRoutingDecision(ChatRoute.GENERAL, call.getArgument(1), "General request", null);
            });
            when(completion.complete(eq(model), anyString(), anyString(), anyDouble(), any()))
                    .thenReturn("response");
            doAnswer(call -> {
                @SuppressWarnings("unchecked")
                java.util.function.Consumer<String> token = call.getArgument(5);
                token.accept("response");
                return null;
            }).when(completion).stream(eq(model), anyString(), anyString(), anyDouble(), any(), any(), any());
            this.service = new ChatService(search, models, completion, history, documents, traceStore,
                    profileSearch, MetadataFieldRegistry.defaults());
        }

        private MockMvc mvc() {
            return MockMvcBuilders.standaloneSetup(new ChatController(service, history, traceStore))
                    .setControllerAdvice(new ApiExceptionHandler()).build();
        }

        private MockHttpServletRequestBuilder sync(String question, String conversation, long userId) {
            return post("/api/chat/ask").contentType(MediaType.APPLICATION_JSON)
                    .content(body(question, conversation)).requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE,
                            user(userId));
        }

        private MockHttpServletRequestBuilder stream(String question, String conversation, long userId) {
            return post("/api/chat/ask/stream").contentType(MediaType.APPLICATION_JSON)
                    .content(body(question, conversation)).requestAttr(BearerAuthenticationFilter.USER_ATTRIBUTE,
                            user(userId));
        }

        private void completeSse(MockMvc mvc, MockHttpServletRequestBuilder request) throws Exception {
            MvcResult initial = mvc.perform(request).andReturn();
            if (initial.getRequest().isAsyncStarted()) mvc.perform(asyncDispatch(initial)).andReturn();
        }

        private String body(String question, String conversation) {
            return "{\"question\":\"" + question + "\",\"mode\":\"CHAT\",\"conversationId\":\""
                    + conversation + "\"}";
        }

        private List<ConversationHistoryService.Turn> current(long userId, String conversation) {
            return List.copyOf(conversation(userId, conversation));
        }

        private List<ConversationHistoryService.Turn> conversation(long userId, String conversation) {
            return turns.computeIfAbsent(userId + ":" + (conversation == null ? "default" : conversation),
                    ignored -> new ArrayList<>());
        }

        private AuthUser user(long userId) {
            return new AuthUser(userId, "user", "hash", "User", "ACTIVE", "USER");
        }
    }
}
