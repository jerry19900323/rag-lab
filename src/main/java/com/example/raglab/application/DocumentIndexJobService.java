package com.example.raglab.application;

import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Executes prepared uploads without holding open their HTTP requests. */
@Service
public class DocumentIndexJobService {
    private static final Logger logger = LoggerFactory.getLogger(DocumentIndexJobService.class);
    private static final String KEY_PREFIX = "rag:index:job:";
    private static final String WORKER_KEY_PREFIX = "rag:index:worker:";
    private final StringRedisTemplate redis;
    private final DocumentIndexingService indexing;
    private final AccessPolicyService access;
    private final ThreadPoolExecutor executor;
    private final Semaphore slots;
    private final ScheduledExecutorService heartbeatExecutor;
    private final Duration ttl;
    private final JsonMapper json = new JsonMapper();
    private final String workerId = UUID.randomUUID().toString();

    public DocumentIndexJobService(StringRedisTemplate redis, DocumentIndexingService indexing,
            AccessPolicyService access,
            @Value("${rag.indexing.async-threads:2}") int threads,
            @Value("${rag.indexing.async-queue-capacity:16}") int queueCapacity,
            @Value("${rag.indexing.async-job-ttl:24h}") Duration ttl) {
        if (threads < 1 || threads > 16 || queueCapacity < 1 || queueCapacity > 1000)
            throw new IllegalArgumentException("Invalid asynchronous indexing worker configuration");
        if (ttl.isNegative() || ttl.isZero())
            throw new IllegalArgumentException("Asynchronous indexing job TTL must be positive");
        this.redis = redis;
        this.indexing = indexing;
        this.access = access;
        this.ttl = ttl;
        this.slots = new Semaphore(threads + queueCapacity);
        AtomicInteger counter = new AtomicInteger();
        this.executor = new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity), runnable -> {
                    Thread thread = new Thread(runnable, "document-index-job-" + counter.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        this.heartbeatExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "document-index-heartbeat");
            thread.setDaemon(true);
            return thread;
        });
        heartbeatExecutor.scheduleAtFixedRate(this::refreshHeartbeat, 0, 10, TimeUnit.SECONDS);
    }

    public JobView submit(DocumentIndexingService.PreparedUpload upload, String documentId,
            String knowledgeBaseId, long ownerId, String requestId) {
        return submit(upload, documentId, knowledgeBaseId, ownerId, requestId, false);
    }

    public JobView submitReplacement(DocumentIndexingService.PreparedUpload upload, String documentId,
            String knowledgeBaseId, long ownerId, String requestId) {
        return submit(upload, documentId, knowledgeBaseId, ownerId, requestId, true);
    }

    private JobView submit(DocumentIndexingService.PreparedUpload upload, String documentId,
            String knowledgeBaseId, long ownerId, String requestId, boolean requireExisting) {
        if (!slots.tryAcquire()) throw new DocumentIndexQueueFullException();
        String jobId = UUID.randomUUID().toString();
        DocumentIngestionMetadata reservation = null;
        boolean accepted = false;
        try {
            reservation = requireExisting
                    ? indexing.beginAsync(upload, documentId, knowledgeBaseId, true)
                    : indexing.beginAsync(upload, documentId, knowledgeBaseId);
            JobView queued = new JobView(jobId, "QUEUED", documentId, reservation.ingestionId(),
                    knowledgeBaseId, null, Instant.now().toString(), null, null);
            refreshHeartbeat();
            save(queued, ownerId);
            DocumentIngestionMetadata acceptedReservation = reservation;
            executor.execute(() -> run(queued, upload, acceptedReservation, ownerId, requestId));
            accepted = true;
            return queued;
        } catch (RuntimeException failure) {
            if (reservation != null) indexing.failAsync(reservation, failure);
            redis.delete(key(jobId));
            if (failure instanceof RejectedExecutionException) throw new DocumentIndexQueueFullException();
            throw failure;
        } finally {
            if (!accepted) slots.release();
        }
    }

    public JobView get(String jobId, long requesterId, boolean admin) {
        try { UUID.fromString(jobId); }
        catch (RuntimeException invalid) { throw new IllegalArgumentException("jobId must be a UUID"); }
        String value = redis.opsForValue().get(key(jobId));
        if (value == null) throw new DocumentIndexJobNotFoundException();
        JsonNode node = json.readTree(value);
        if (!admin && node.path("ownerId").asLong() != requesterId)
            throw new DocumentIndexJobNotFoundException();
        JobView view = new JobView(jobId, field(node, "status"), field(node, "documentId"),
                field(node, "ingestionId"), field(node, "knowledgeBaseId"), field(node, "error"),
                field(node, "submittedAt"), field(node, "startedAt"), field(node, "finishedAt"));
        if (("QUEUED".equals(view.status()) || "RUNNING".equals(view.status()))
                && !Boolean.TRUE.equals(redis.hasKey(WORKER_KEY_PREFIX + field(node, "workerId")))) {
            view = new JobView(jobId, "FAILED", view.documentId(), view.ingestionId(), view.knowledgeBaseId(),
                    "Indexing worker stopped before completion; retry the upload", view.submittedAt(),
                    view.startedAt(), Instant.now().toString());
            save(view, node.path("ownerId").asLong());
        }
        return view;
    }

    private void run(JobView queued, DocumentIndexingService.PreparedUpload upload,
            DocumentIngestionMetadata reservation, long ownerId, String requestId) {
        try (MDC.MDCCloseable ignored = MDC.putCloseable("requestId", requestId == null ? "" : requestId)) {
            String startedAt = Instant.now().toString();
            boolean indexingStarted = false;
            try {
                save(new JobView(queued.jobId(), "RUNNING", queued.documentId(),
                        reservation.ingestionId(), queued.knowledgeBaseId(), null,
                        queued.submittedAt(), startedAt, null), ownerId);
                access.requireMaintainBase(ownerId, queued.knowledgeBaseId());
                indexingStarted = true;
                DocumentIndexingResult result = indexing.indexPreparedAsync(upload, reservation);
                try {
                    save(new JobView(queued.jobId(), "SUCCEEDED", result.documentId(), result.ingestionId(),
                            queued.knowledgeBaseId(), null, queued.submittedAt(), startedAt,
                            Instant.now().toString()), ownerId);
                } catch (RuntimeException statusFailure) {
                    logger.warn("Completed document could not update its Redis job status: jobId={}",
                            queued.jobId(), statusFailure);
                }
            } catch (RuntimeException failure) {
                if (!indexingStarted) indexing.failAsync(reservation, failure);
                logger.error("Asynchronous document indexing failed: jobId={}, exceptionType={}",
                        queued.jobId(), failure.getClass().getSimpleName(), failure);
                save(new JobView(queued.jobId(), "FAILED", queued.documentId(), reservation.ingestionId(),
                        queued.knowledgeBaseId(), safeError(failure), queued.submittedAt(), startedAt,
                        Instant.now().toString()), ownerId);
            }
        } finally {
            slots.release();
        }
    }

    private String safeError(RuntimeException failure) {
        if (failure instanceof AccessDeniedException) return "Knowledge base maintenance permission was revoked";
        if (failure instanceof DocumentIndexingConflictException) return failure.getMessage();
        if (failure instanceof IllegalArgumentException) return failure.getMessage();
        return "Document indexing failed; check server logs with the job ID";
    }

    private void save(JobView view, long ownerId) {
        Map<String, Object> value = new HashMap<>();
        value.put("ownerId", ownerId);
        value.put("workerId", workerId);
        value.put("status", view.status());
        value.put("documentId", view.documentId());
        value.put("ingestionId", view.ingestionId());
        value.put("knowledgeBaseId", view.knowledgeBaseId());
        value.put("error", view.error());
        value.put("submittedAt", view.submittedAt());
        value.put("startedAt", view.startedAt());
        value.put("finishedAt", view.finishedAt());
        redis.opsForValue().set(key(view.jobId()), json.writeValueAsString(value), ttl);
    }

    private String field(JsonNode node, String name) {
        JsonNode value = node.path(name);
        return value.isNull() || value.isMissingNode() ? null : value.asText();
    }

    private String key(String jobId) { return KEY_PREFIX + jobId; }

    private void refreshHeartbeat() {
        try {
            redis.opsForValue().set(WORKER_KEY_PREFIX + workerId, "alive", Duration.ofSeconds(45));
        } catch (RuntimeException failure) {
            logger.warn("Document indexing worker heartbeat failed: exceptionType={}",
                    failure.getClass().getSimpleName());
        }
    }

    @PreDestroy
    public void shutdown() {
        heartbeatExecutor.shutdownNow();
        executor.shutdown();
    }

    public record JobView(String jobId, String status, String documentId, String ingestionId,
            String knowledgeBaseId, String error, String submittedAt, String startedAt,
            String finishedAt) {}
}
