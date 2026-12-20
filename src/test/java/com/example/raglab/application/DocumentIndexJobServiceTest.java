package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class DocumentIndexJobServiceTest {
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final DocumentIndexingService indexing = mock(DocumentIndexingService.class);
    private final AccessPolicyService access = mock(AccessPolicyService.class);
    private final Map<String, String> data = new ConcurrentHashMap<>();

    @Test
    void storesResultAndRestrictsPollingToOwnerOrAdmin() throws Exception {
        stubRedis();
        var service = new DocumentIndexJobService(redis, indexing, access, 1, 2, Duration.ofHours(1));
        try {
            var upload = upload();
            var result = new DocumentIndexingResult("doc-1", "ing-1", "notes.txt", "TEXT",
                    "hash", 4, 1, Instant.now(), "summary", "GENERATED", "FULL", "base-1");
            var reservation = reservation();
            when(indexing.beginAsync(upload, "doc-1", "base-1")).thenReturn(reservation);
            when(indexing.indexPreparedAsync(upload, reservation)).thenReturn(result);

            var queued = service.submit(upload, "doc-1", "base-1", 7, "request-1");
            assertThat(queued.status()).isEqualTo("QUEUED");
            assertThat(queued.ingestionId()).isEqualTo("ing-1");
            assertThatThrownBy(() -> service.get(queued.jobId(), 8, false))
                    .isInstanceOf(DocumentIndexJobNotFoundException.class);

            DocumentIndexJobService.JobView finished = awaitFinished(service, queued.jobId());
            assertThat(finished.status()).isEqualTo("SUCCEEDED");
            assertThat(finished.documentId()).isEqualTo("doc-1");
            assertThat(finished.ingestionId()).isEqualTo("ing-1");
            assertThat(service.get(queued.jobId(), 8, true).status()).isEqualTo("SUCCEEDED");
            verify(access).requireMaintainBase(7, "base-1");
        } finally {
            service.shutdown();
        }
    }

    @Test
    void recordsBackgroundFailureWithoutExposingInternalMessage() throws Exception {
        stubRedis();
        var service = new DocumentIndexJobService(redis, indexing, access, 1, 2, Duration.ofHours(1));
        try {
            var upload = upload();
            var reservation = reservation();
            when(indexing.beginAsync(upload, "doc-1", "base-1")).thenReturn(reservation);
            when(indexing.indexPreparedAsync(upload, reservation))
                    .thenThrow(new IllegalStateException("secret provider details"));
            var queued = service.submit(upload, "doc-1", "base-1", 7, null);
            var finished = awaitFinished(service, queued.jobId());
            assertThat(finished.status()).isEqualTo("FAILED");
            assertThat(finished.error()).doesNotContain("secret provider details");
        } finally {
            service.shutdown();
        }
    }

    @Test
    void replacementRequiresExistingDocumentAtReservationTime() throws Exception {
        stubRedis();
        var service = new DocumentIndexJobService(redis, indexing, access, 1, 2, Duration.ofHours(1));
        try {
            var upload = upload();
            when(indexing.beginAsync(upload, "doc-1", "base-1", true))
                    .thenThrow(new DocumentNotFoundException("doc-1"));

            assertThatThrownBy(() -> service.submitReplacement(upload, "doc-1", "base-1", 7, null))
                    .isInstanceOf(DocumentNotFoundException.class);
            verify(indexing).beginAsync(upload, "doc-1", "base-1", true);
        } finally {
            service.shutdown();
        }
    }

    @Test
    void rejectsWhenWorkersAndWaitingQueueAreFull() throws Exception {
        stubRedis();
        var service = new DocumentIndexJobService(redis, indexing, access, 1, 1, Duration.ofHours(1));
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            var upload = upload();
            var reservation = reservation();
            when(indexing.beginAsync(upload, "doc-1", "base-1")).thenReturn(reservation);
            when(indexing.indexPreparedAsync(upload, reservation)).thenAnswer(invocation -> {
                started.countDown();
                release.await(2, TimeUnit.SECONDS);
                return new DocumentIndexingResult("doc-1", "ing-1", "notes.txt", "TEXT",
                        "hash", 4, 1, Instant.now());
            });
            service.submit(upload, "doc-1", "base-1", 7, null);
            assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
            service.submit(upload, "doc-1", "base-1", 7, null);
            assertThatThrownBy(() -> service.submit(upload, "doc-1", "base-1", 7, null))
                    .isInstanceOf(DocumentIndexQueueFullException.class);
        } finally {
            release.countDown();
            service.shutdown();
        }
    }

    private DocumentIndexingService.PreparedUpload upload() {
        return new DocumentIndexingService.PreparedUpload(
                new DocumentProcessingResult("notes.txt", "TEXT", 4, 0, 800, 100, List.of()),
                "hash", "text/plain");
    }

    private DocumentIngestionMetadata reservation() {
        return new DocumentIngestionMetadata("doc-1", "ing-1", "notes.txt", "TEXT",
                "hash", 4, 1, Instant.now(), null, null, null, null, null, "base-1");
    }

    private void stubRedis() {
        when(redis.opsForValue()).thenReturn(values);
        when(redis.hasKey(anyString())).thenReturn(true);
        when(values.get(anyString())).thenAnswer(invocation -> data.get(invocation.getArgument(0)));
        doAnswer(invocation -> {
            data.put(invocation.getArgument(0), invocation.getArgument(1));
            return null;
        }).when(values).set(anyString(), anyString(), any(Duration.class));
    }

    private DocumentIndexJobService.JobView awaitFinished(DocumentIndexJobService service, String jobId)
            throws InterruptedException {
        for (int attempt = 0; attempt < 100; attempt++) {
            var view = service.get(jobId, 7, false);
            if ("SUCCEEDED".equals(view.status()) || "FAILED".equals(view.status())) return view;
            Thread.sleep(10);
        }
        throw new AssertionError("Job did not finish");
    }
}
