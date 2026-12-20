package com.example.raglab.api;

import com.example.raglab.application.ChatRequest;
import com.example.raglab.application.ChatResponse;
import com.example.raglab.application.ChatService;
import com.example.raglab.application.AuthUser;
import com.example.raglab.application.ConversationHistoryService;
import com.example.raglab.application.ChatTraceService;
import com.example.raglab.application.PagedResult;
import com.example.raglab.application.DocumentMetadataQuery;
import com.example.raglab.application.HistoricalSource;
import com.example.raglab.application.DocumentScopeService;
import com.example.raglab.application.ChatExecutionContext;
import com.example.raglab.application.ConversationDiagnostics;
import com.example.raglab.infrastructure.auth.BearerAuthenticationFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/chat")
public class ChatController {
    private static final Logger logger = LoggerFactory.getLogger(ChatController.class);
    private final ChatService service;
    private final ConversationHistoryService history;
    private final ChatTraceService traces;
    private final Executor chatRequestExecutor;
    private final DocumentMetadataQuery documents;
    private final DocumentScopeService documentScopes;
    private final ChatTimeoutSettings timeoutSettings;
    private final ChatExecutionScheduler lifecycleScheduler;

    @Autowired
    public ChatController(ChatService service, ConversationHistoryService history, ChatTraceService traces,
            ObjectProvider<ChatRequestExecutor> chatRequestExecutor,
            ObjectProvider<DocumentMetadataQuery> documents,
            ObjectProvider<DocumentScopeService> documentScopes,
            ObjectProvider<ChatTimeoutSettings> timeoutSettings,
            ObjectProvider<ChatExecutionScheduler> lifecycleScheduler) {
        this.service = service;
        this.history = history;
        this.traces = traces;
        this.chatRequestExecutor = chatRequestExecutor.getIfAvailable();
        this.documents = documents.getIfAvailable();
        this.documentScopes = documentScopes.getIfAvailable();
        this.timeoutSettings = timeoutSettings.getIfAvailable(ChatController::defaultTimeoutSettings);
        this.lifecycleScheduler = lifecycleScheduler.getIfAvailable(ChatExecutionScheduler::new);
    }

    public ChatController(ChatService service, ConversationHistoryService history, ChatTraceService traces) {
        this.service = service;
        this.history = history;
        this.traces = traces;
        this.chatRequestExecutor = null;
        this.documents = null;
        this.documentScopes = null;
        this.timeoutSettings = defaultTimeoutSettings();
        this.lifecycleScheduler = new ChatExecutionScheduler();
    }

    public ChatController(ChatService service, ConversationHistoryService history, ChatTraceService traces,
            ObjectProvider<ChatRequestExecutor> chatRequestExecutor,
            ObjectProvider<DocumentMetadataQuery> documents,
            ObjectProvider<DocumentScopeService> documentScopes) {
        this.service = service;
        this.history = history;
        this.traces = traces;
        this.chatRequestExecutor = chatRequestExecutor.getIfAvailable();
        this.documents = documents.getIfAvailable();
        this.documentScopes = documentScopes.getIfAvailable();
        this.timeoutSettings = defaultTimeoutSettings();
        this.lifecycleScheduler = new ChatExecutionScheduler();
    }

    public ChatController(ChatService service, ConversationHistoryService history, ChatTraceService traces,
            ObjectProvider<ChatRequestExecutor> chatRequestExecutor) {
        this.service = service;
        this.history = history;
        this.traces = traces;
        this.chatRequestExecutor = chatRequestExecutor.getIfAvailable();
        this.documents = null;
        this.documentScopes = null;
        this.timeoutSettings = defaultTimeoutSettings();
        this.lifecycleScheduler = new ChatExecutionScheduler();
    }

    @PostMapping("/conversations")
    @ResponseStatus(HttpStatus.CREATED)
    public ConversationHistoryService.ConversationView createConversation(HttpServletRequest request) {
        long userId = userId(request);
        ConversationHistoryService.ConversationView created = history.create(userId);
        logger.info("Chat conversation identity diagnostic: stage=conversation_created, userIdFingerprint={}, "
                        + "resolvedConversationIdFingerprint={}, conversationIdSource=SERVER_CREATED",
                ConversationDiagnostics.userFingerprint(userId),
                ConversationDiagnostics.conversationFingerprint(created.conversationId()));
        return created;
    }

    @GetMapping("/conversations")
    public List<ConversationHistoryService.ConversationView> listConversations(HttpServletRequest request) {
        return history.list(userId(request));
    }

    @GetMapping("/conversations/page")
    public PagedResult<ConversationHistoryService.ConversationView> conversationPage(
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
            HttpServletRequest request) {
        return history.pageConversations(userId(request), page, size);
    }

    @GetMapping("/conversations/{conversationId}/messages")
    public List<ConversationHistoryService.Turn> messages(@PathVariable String conversationId,
            HttpServletRequest request) {
        long userId = userId(request);
        return history.recent(userId, conversationId).stream()
                .filter(turn -> canDisplayTurn(userId, turn)).map(this::authorizedTurn).toList();
    }

    @GetMapping("/conversations/{conversationId}/messages/page")
    public PagedResult<ConversationHistoryService.Turn> messagePage(@PathVariable String conversationId,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "oldest") String order,
            HttpServletRequest request) {
        if (!"oldest".equals(order) && !"newest".equals(order))
            throw new IllegalArgumentException("order must be oldest or newest");
        PagedResult<ConversationHistoryService.Turn> result = "newest".equals(order)
                ? history.page(userId(request), conversationId, page, size, true)
                : history.page(userId(request), conversationId, page, size);
        long userId = userId(request);
        return PagedResult.of(result.items().stream().filter(turn -> canDisplayTurn(userId, turn))
                .map(this::authorizedTurn).toList(), page, size,
                result.totalElements());
    }

    @GetMapping("/conversations/{conversationId}/traces")
    public PagedResult<ChatTraceService.Trace> traces(@PathVariable String conversationId,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
            HttpServletRequest request) {
        long userId = userId(request);
        PagedResult<ChatTraceService.Trace> result = traces.page(userId, conversationId, page, size);
        if (documentScopes == null) return result;
        return PagedResult.of(result.items().stream().filter(trace -> Boolean.TRUE.equals(trace.provenanceKnown())
                        && trace.accessDocumentIds().stream().allMatch(id ->
                                documentScopes.canReadDocument(userId, id))).toList(),
                page, size, result.totalElements());
    }

    @DeleteMapping("/conversations/{conversationId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteConversation(@PathVariable String conversationId, HttpServletRequest request) {
        long userId = userId(request);
        history.delete(userId, conversationId);
        traces.delete(userId, conversationId);
    }

    @PostMapping("/ask")
    public ChatResponse ask(@RequestBody ChatRequest request, HttpServletRequest httpRequest) {
        long userId = userId(httpRequest);
        logConversationRequest("sync_request_received", request, userId);
        return service.ask(request, userId);
    }

    @PostMapping(value = "/ask/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestBody ChatRequest request, HttpServletRequest httpRequest) {
        long userId = userId(httpRequest);
        logConversationRequest("sse_request_received", request, userId);
        service.validateScope(request, userId);
        long sseTimeoutMs = timeoutSettings.sseContainer().toMillis();
        long executionTimeoutMs = timeoutSettings.execution().toMillis();
        long modelCallTimeoutMs = timeoutSettings.modelCall().toMillis();
        long heartbeatMs = timeoutSettings.heartbeat().toMillis();
        SseEmitter emitter = new SseEmitter(sseTimeoutMs);
        AtomicReference<String> requestId = new AtomicReference<>("pending");
        AtomicReference<String> lastStep = new AtomicReference<>("accepted");
        AtomicBoolean terminal = new AtomicBoolean();
        AtomicReference<FutureTask<Void>> execution = new AtomicReference<>();
        long acceptedNanos = System.nanoTime();
        ChatExecutionContext executionContext = new ChatExecutionContext(acceptedNanos,
                timeoutSettings.execution(), timeoutSettings.modelCall());
        AtomicLong firstStatusMs = new AtomicLong(-1);
        AtomicLong firstTokenMs = new AtomicLong(-1);
        AtomicReference<ScheduledFuture<?>> deadlineTask = new AtomicReference<>();
        AtomicReference<ScheduledFuture<?>> heartbeatTask = new AtomicReference<>();
        Runnable cleanup = () -> {
            ScheduledFuture<?> deadline = deadlineTask.getAndSet(null);
            if (deadline != null) deadline.cancel(false);
            ScheduledFuture<?> heartbeat = heartbeatTask.getAndSet(null);
            if (heartbeat != null) heartbeat.cancel(false);
        };
        logger.info("Chat SSE stream accepted: sseContainerTimeoutMs={}, executionTimeoutMs={}, "
                        + "connectTimeoutMs={}, "
                        + "modelCallTimeoutMs={}, heartbeatIntervalMs={}",
                sseTimeoutMs, executionTimeoutMs, timeoutSettings.connect().toMillis(), modelCallTimeoutMs,
                heartbeatMs);
        deadlineTask.set(lifecycleScheduler.schedule(() -> {
            if (!terminal.compareAndSet(false, true)) return;
            executionContext.terminate(ChatExecutionContext.Termination.APPLICATION_TIMEOUT);
            FutureTask<Void> pending = execution.get();
            boolean cancellationRequested = pending != null && pending.cancel(true);
            boolean errorDelivered = sendTerminal(emitter, "error", Map.of(
                    "message", "Chat request exceeded the application execution limit",
                    "code", "APPLICATION_TIMEOUT", "timeoutType", "APPLICATION"));
            logger.warn("Chat application deadline reached: requestId={}, lastStep={}, timeoutMs={}, elapsedMs={}, "
                            + "remainingBudgetMs=0, firstStatusMs={}, firstTokenMs={}, cancellationRequested={}, "
                            + "errorEventDelivered={}", requestId.get(), lastStep.get(), executionTimeoutMs,
                    elapsedMs(acceptedNanos), observedOrMissing(firstStatusMs), observedOrMissing(firstTokenMs),
                    cancellationRequested, errorDelivered);
            cleanup.run();
            emitter.complete();
        }, executionTimeoutMs, TimeUnit.MILLISECONDS));
        heartbeatTask.set(lifecycleScheduler.scheduleAtFixedRate(() -> {
            if (terminal.get()) return;
            try {
                emitter.send(SseEmitter.event().comment("heartbeat"));
            } catch (IOException | IllegalStateException exception) {
                if (!terminal.compareAndSet(false, true)) return;
                executionContext.terminate(ChatExecutionContext.Termination.CLIENT_DISCONNECT);
                FutureTask<Void> pending = execution.get();
                boolean cancellationRequested = pending != null && pending.cancel(true);
                logger.info("Chat SSE heartbeat detected a disconnected client: requestId={}, lastStep={}, "
                                + "elapsedMs={}, cancellationRequested={}", requestId.get(), lastStep.get(),
                        elapsedMs(acceptedNanos), cancellationRequested);
                cleanup.run();
            }
        }, heartbeatMs, heartbeatMs, TimeUnit.MILLISECONDS));
        emitter.onTimeout(() -> {
            if (!terminal.compareAndSet(false, true)) return;
            executionContext.terminate(ChatExecutionContext.Termination.SSE_CONTAINER_TIMEOUT);
            FutureTask<Void> pending = execution.get();
            boolean cancellationRequested = pending != null && pending.cancel(true);
            String message = "Chat request timed out before completion";
            boolean errorDelivered = sendTerminal(emitter, "error", Map.of("message", message,
                    "code", "SSE_CONTAINER_TIMEOUT", "timeoutType", "SSE_CONTAINER"));
            logger.warn("Chat SSE container timed out: requestId={}, lastStep={}, timeoutMs={}, elapsedMs={}, "
                            + "remainingExecutionBudgetMs={}, firstStatusMs={}, firstTokenMs={}, "
                            + "cancellationRequested={}, errorEventDelivered={}", requestId.get(), lastStep.get(),
                    sseTimeoutMs, elapsedMs(acceptedNanos), executionContext.remainingMillis(),
                    observedOrMissing(firstStatusMs), observedOrMissing(firstTokenMs), cancellationRequested,
                    errorDelivered);
            cleanup.run();
            emitter.complete();
        });
        emitter.onError(error -> {
            boolean firstTerminal = terminal.compareAndSet(false, true);
            if (firstTerminal) executionContext.terminate(ChatExecutionContext.Termination.CLIENT_DISCONNECT);
            FutureTask<Void> pending = execution.get();
            boolean cancellationRequested = firstTerminal && pending != null && pending.cancel(true);
            logger.warn("Chat SSE emitter reported an error: requestId={}, lastStep={}, elapsedMs={}, "
                            + "firstStatusMs={}, firstTokenMs={}, exceptionType={}, rootCauseType={}",
                    requestId.get(), lastStep.get(), elapsedMs(acceptedNanos), observedOrMissing(firstStatusMs),
                    observedOrMissing(firstTokenMs), error.getClass().getSimpleName(), rootCauseType(error), error);
            logger.info("Chat SSE disconnect cancellation requested: requestId={}, cancellationRequested={}",
                    requestId.get(), cancellationRequested);
            cleanup.run();
        });
        emitter.onCompletion(() -> {
            if (terminal.compareAndSet(false, true)) {
                executionContext.terminate(ChatExecutionContext.Termination.CLIENT_DISCONNECT);
                FutureTask<Void> pending = execution.get();
                if (pending != null) pending.cancel(true);
            }
            cleanup.run();
            logger.info("Chat SSE emitter completed: requestId={}, lastStep={}, elapsedMs={}, firstStatusMs={}, "
                            + "firstTokenMs={}", requestId.get(), lastStep.get(), elapsedMs(acceptedNanos),
                    observedOrMissing(firstStatusMs), observedOrMissing(firstTokenMs));
        });
        Runnable chatTask = () -> {
            try (ChatExecutionContext.Scope ignored = ChatExecutionContext.install(executionContext)) {
                logConversationRequest("sse_async_task_started", request, userId);
                service.stream(request, userId, sources -> send(emitter, "sources", sources, terminal),
                        token -> {
                            recordFirstEvent("token", requestId.get(), firstTokenMs, acceptedNanos);
                            send(emitter, "token", Map.of("text", token), terminal);
                        },
                        progress -> {
                            Object id = progress.get("requestId");
                            if (id != null) requestId.set(id.toString());
                            Object step = progress.get("step");
                            if (step != null) lastStep.set(step.toString());
                            recordFirstEvent("status", requestId.get(), firstStatusMs, acceptedNanos);
                            send(emitter, "status", progress, terminal);
                        });
                if (terminal.compareAndSet(false, true)) {
                    boolean doneDelivered = sendTerminal(emitter, "done", Map.of());
                    logger.info("Chat SSE finished: requestId={}, lastStep={}, elapsedMs={}, firstStatusMs={}, "
                                    + "firstTokenMs={}, doneEventDelivered={}",
                            requestId.get(), lastStep.get(), elapsedMs(acceptedNanos),
                            observedOrMissing(firstStatusMs), observedOrMissing(firstTokenMs), doneDelivered);
                    emitter.complete();
                }
            } catch (RuntimeException exception) {
                logger.error("Chat SSE task failed: requestId={}, lastStep={}, elapsedMs={}, firstStatusMs={}, "
                                + "firstTokenMs={}, exceptionType={}, rootCauseType={}",
                        requestId.get(), lastStep.get(), elapsedMs(acceptedNanos), observedOrMissing(firstStatusMs),
                        observedOrMissing(firstTokenMs), exception.getClass().getSimpleName(),
                        rootCauseType(exception), exception);
                if (!terminal.compareAndSet(false, true)) return;
                try {
                    cleanup.run();
                    ChatExecutionContext.Termination cause = executionContext.termination();
                    boolean evidenceProtocolFailure = hasCause(exception,
                            com.example.raglab.application.EvidenceReviewProtocolException.class);
                    String code = evidenceProtocolFailure ? "EVIDENCE_REVIEW_PROTOCOL_ERROR"
                            : cause == ChatExecutionContext.Termination.MODEL_CALL_TIMEOUT
                                    ? "MODEL_CALL_TIMEOUT" : "CHAT_REQUEST_FAILED";
                    String timeoutType = evidenceProtocolFailure ? "NOT_A_TIMEOUT" : cause.name();
                    boolean errorDelivered = sendTerminal(emitter, "error", Map.of("message",
                            exception.getMessage() == null ? "Chat request failed" : exception.getMessage(),
                            "code", code, "timeoutType", timeoutType));
                    logger.info("Chat SSE failure event handled: requestId={}, lastStep={}, errorEventDelivered={}",
                            requestId.get(), lastStep.get(), errorDelivered);
                    emitter.complete();
                } catch (RuntimeException | Error disconnected) {
                    logger.warn("Chat SSE error event could not be delivered: requestId={}, exceptionType={}, "
                                    + "rootCauseType={}", requestId.get(), disconnected.getClass().getSimpleName(),
                            rootCauseType(disconnected), disconnected);
                    emitter.completeWithError(disconnected);
                }
            } finally {
                cleanup.run();
            }
        };
        try {
            if (chatRequestExecutor == null) CompletableFuture.runAsync(chatTask);
            else {
                FutureTask<Void> future = new FutureTask<>(chatTask, null);
                execution.set(future);
                if (terminal.get()) future.cancel(true);
                chatRequestExecutor.execute(future);
            }
        } catch (RejectedExecutionException rejected) {
            FutureTask<Void> pending = execution.get();
            if (pending != null) pending.cancel(false);
            logger.warn("Chat SSE request rejected by bounded executor: requestId={}, queueCapacityExceeded=true",
                    requestId.get());
            executionContext.terminate(ChatExecutionContext.Termination.EXECUTOR_REJECTED);
            if (terminal.compareAndSet(false, true)) {
                cleanup.run();
                boolean errorDelivered = sendTerminal(emitter, "error", Map.of(
                        "message", "Chat service is busy; please retry.", "code", "EXECUTOR_REJECTED"));
                logger.info("Chat SSE rejected request handled: requestId={}, errorEventDelivered={}",
                        requestId.get(), errorDelivered);
                emitter.complete();
            }
        }
        return emitter;
    }

    private boolean hasCause(Throwable failure, Class<? extends Throwable> type) {
        Throwable current = failure;
        while (current != null) {
            if (type.isInstance(current)) return true;
            if (current.getCause() == current) break;
            current = current.getCause();
        }
        return false;
    }

    private static ChatTimeoutSettings defaultTimeoutSettings() {
        return new ChatTimeoutSettings(java.time.Duration.ofSeconds(330), java.time.Duration.ofSeconds(300),
                java.time.Duration.ofSeconds(120), java.time.Duration.ofSeconds(15));
    }

    private void send(SseEmitter emitter, String event, Object data, AtomicBoolean terminal) {
        if (terminal.get()) throw new java.util.concurrent.CancellationException("Chat stream is no longer writable");
        try {
            emitter.send(SseEmitter.event().name(event).data(data));
        } catch (IOException exception) {
            throw new IllegalStateException("Chat stream disconnected", exception);
        }
    }

    private boolean sendTerminal(SseEmitter emitter, String event, Object data) {
        try {
            emitter.send(SseEmitter.event().name(event).data(data));
            return true;
        } catch (IOException | IllegalStateException exception) {
            logger.warn("Chat SSE terminal event could not be delivered: event={}, exceptionType={}, rootCauseType={}",
                    event, exception.getClass().getSimpleName(), rootCauseType(exception));
            return false;
        }
    }

    private void recordFirstEvent(String event, String requestId, AtomicLong firstEventMs, long acceptedNanos) {
        long elapsed = elapsedMs(acceptedNanos);
        if (firstEventMs.compareAndSet(-1, elapsed)) {
            logger.info("Chat SSE first event observed: requestId={}, event={}, elapsedMs={}",
                    requestId, event, elapsed);
        }
    }

    private long observedOrMissing(AtomicLong value) {
        return value.get();
    }

    private long elapsedMs(long startedNanos) {
        return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
    }

    private long userId(HttpServletRequest request) {
        AuthUser user = (AuthUser) request.getAttribute(BearerAuthenticationFilter.USER_ATTRIBUTE);
        if (user == null) throw new IllegalStateException("Authenticated user is required");
        return user.userId();
    }

    private void logConversationRequest(String stage, ChatRequest request, long userId) {
        String conversationId = request.conversationId();
        logger.info("Chat conversation identity diagnostic: stage={}, userIdFingerprint={}, "
                        + "requestConversationIdFingerprint={}, resolvedConversationIdFingerprint={}, "
                        + "conversationIdPresent={}, conversationIdSource={}",
                stage, ConversationDiagnostics.userFingerprint(userId),
                ConversationDiagnostics.conversationFingerprint(conversationId),
                ConversationDiagnostics.conversationFingerprint(conversationId), conversationId != null,
                conversationId == null ? "LEGACY_DEFAULT" : "REQUEST");
    }

    private ConversationHistoryService.Turn authorizedTurn(ConversationHistoryService.Turn turn) {
        if (documents == null || turn.sources().isEmpty()) return turn;
        List<HistoricalSource> sources = turn.sources().stream().map(citation -> {
            if (!citation.available() || citation.source() == null) return citation;
            if (documents.findDocument(citation.source().documentId()).isPresent()) return citation;
            return new HistoricalSource(citation.number(), false, "DOCUMENT_UNAVAILABLE", null);
        }).toList();
        return new ConversationHistoryService.Turn(turn.question(), turn.answer(), sources,
                turn.provenanceKnown(), turn.turnId(), turn.requestId(), turn.createdAt(), turn.turnIndex());
    }

    private boolean canDisplayTurn(long userId, ConversationHistoryService.Turn turn) {
        return documentScopes == null || documentScopes.canReuseTurn(userId, turn);
    }

    private String rootCauseType(Throwable failure) {
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        return root.getClass().getSimpleName();
    }
}
