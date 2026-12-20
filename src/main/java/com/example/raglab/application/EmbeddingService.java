package com.example.raglab.application;

import java.time.Duration;
import java.net.URI;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.security.cert.CertificateException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

/** Calls the configured text embedding model for both indexing and search. */
@Service
public class EmbeddingService {
    private static final Logger logger = LoggerFactory.getLogger(EmbeddingService.class);
    /** Embedding 请求是无状态推理；只对明确的临时故障额外尝试一次。 */
    private static final int MAX_RETRIES = 1;

    private final ModelSelectionResolver resolver;
    private final RestClient client;

    @Autowired
    public EmbeddingService(ModelSelectionResolver resolver) {
        this(resolver, createClient());
    }

    EmbeddingService(ModelSelectionResolver resolver, RestClient client) {
        this.resolver = resolver;
        this.client = client;
    }

    private static RestClient createClient() {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory();
        factory.setReadTimeout(Duration.ofSeconds(30));
        return RestClient.builder().requestFactory(factory).build();
    }

    public boolean configured() { return resolver.resolve(ModelPurpose.EMBEDDING).isPresent(); }

    public String modelKey() {
        ResolvedModel model = resolver.resolve(ModelPurpose.EMBEDDING).orElseThrow();
        return model.provider() + ":" + (model.accountId() == null ? "" : model.accountId() + ":") + model.modelId();
    }

    public List<Float> embed(String text) {
        return embed(text, false);
    }

    /** 文档入库时对临时网络故障执行有界恢复；查询侧继续使用原单次请求语义。 */
    public List<Float> embedForIndexing(String text) {
        return embed(text, true);
    }

    /** Resolve the embedding binding once for one document generation and reuse the snapshot for every chunk. */
    public IndexingSession openIndexingSession() {
        ResolvedModel model = resolveOptionalModel().orElse(null);
        return new ResolvedIndexingSession(model);
    }

    /** 单次检索会话解析一次绑定；查询侧保持原有不重试语义。 */
    public SearchSession openSearchSession() {
        ResolvedModel model = resolveOptionalModel().orElse(null);
        return new ResolvedSearchSession(model);
    }

    private List<Float> embed(String text, boolean retryTransientFailures) {
        long resolutionStarted = System.nanoTime();
        ResolvedModel model = resolveOptionalModel()
                .orElseThrow(() -> new EmbeddingException("No EMBEDDING model is configured"));
        return embed(text, retryTransientFailures, model, elapsedMs(resolutionStarted));
    }

    private List<Float> embed(String text, boolean retryTransientFailures, ResolvedModel model,
            long resolutionElapsedMs) {
        if (text == null || text.isBlank()) throw new IllegalArgumentException("Embedding text is required");
        if (model.provider() != ModelProvider.CLOUDFLARE && model.provider() != ModelProvider.OPENAI
                && model.provider() != ModelProvider.DASHSCOPE) {
            throw new EmbeddingException("The configured embedding provider has no inference adapter");
        }
        String base = model.apiBaseUrl();
        if (model.provider() == ModelProvider.CLOUDFLARE
                && (base == null || base.endsWith("/client/v4"))) {
            base = "https://api.cloudflare.com/client/v4/accounts/" + model.accountId() + "/ai/v1";
        } else if (base == null) {
            base = model.provider() == ModelProvider.OPENAI ? "https://api.openai.com/v1"
                    : "https://dashscope-intl.aliyuncs.com/compatible-mode/v1";
        }
        String endpoint = base + "/embeddings";
        String endpointHost = endpointHost(endpoint);
        Map<?, ?> response;
        long requestStarted = System.nanoTime();
        int applicationAttempt = 0;
        while (true) {
            applicationAttempt++;
            long attemptStarted = System.nanoTime();
            logger.info("Embedding request started: requestId={}, analysisId={}, usage=EMBEDDING, provider={}, "
                            + "modelId={}, endpointHost={}, inputCharacters={}, modelResolutionMs={}, "
                            + "applicationAttempt={}, maxAttempts={}, proxyConfigured={}, "
                            + "systemProxyDiscoveryEnabled={}, explicitTrustStoreConfigured={}",
                    MDC.get("requestId"), MDC.get("analysisId"), model.provider(), model.modelId(), endpointHost,
                    text.length(), resolutionElapsedMs, applicationAttempt, MAX_RETRIES + 1, proxyConfigured(),
                    systemProxyDiscoveryEnabled(), explicitTrustStoreConfigured());
            try {
                response = client.post().uri(endpoint)
                        .headers(headers -> headers.setBearerAuth(model.apiKey()))
                        .body(Map.of("model", model.modelId(), "input", text))
                        .retrieve().body(Map.class);
                break;
            } catch (RuntimeException exception) {
                boolean retryable = retryTransientFailures && applicationAttempt <= MAX_RETRIES
                        && isRetryable(exception)
                        && !Thread.currentThread().isInterrupted();
                logger.warn("Embedding request failed: requestId={}, analysisId={}, usage=EMBEDDING, provider={}, "
                                + "modelId={}, endpointHost={}, stage=HTTP_REQUEST, attempt={}, elapsedMs={}, "
                                + "totalElapsedMs={}, failureCode={}, exceptionTypes={}, httpStatus={}, retry={}",
                        MDC.get("requestId"), MDC.get("analysisId"), model.provider(), model.modelId(), endpointHost,
                        applicationAttempt, elapsedMs(attemptStarted), elapsedMs(requestStarted),
                        failureCode(exception), exceptionTypes(exception), httpStatus(exception), retryable);
                if (!retryable) {
                    if (exception instanceof EmbeddingException embeddingException) throw embeddingException;
                    throw new EmbeddingException("Embedding provider request failed", exception);
                }
                sleepBeforeRetry(applicationAttempt, requestStarted);
            }
        }
        long roundTripElapsedMs = elapsedMs(requestStarted);
        long validationStarted = System.nanoTime();
        try {
            if (response == null || !(response.get("data") instanceof List<?> data) || data.isEmpty()
                    || !(data.get(0) instanceof Map<?, ?> first)
                    || !(first.get("embedding") instanceof List<?> values) || values.isEmpty()) {
                logger.warn("Embedding response validation failed: requestId={}, analysisId={}, provider={}, "
                                + "modelId={}, stage=RESPONSE_VALIDATION, roundTripMs={}, responseType={}, "
                                + "failureCode=VECTOR_MISSING",
                        MDC.get("requestId"), MDC.get("analysisId"), model.provider(), model.modelId(),
                        roundTripElapsedMs, response == null ? "null" : response.getClass().getSimpleName());
                throw new EmbeddingException("Embedding provider returned no vector");
            }
            List<Float> vector = values.stream().map(value -> {
                if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue())) {
                    logger.warn("Embedding response validation failed: requestId={}, analysisId={}, provider={}, "
                                    + "modelId={}, stage=RESPONSE_VALIDATION, roundTripMs={}, vectorSize={}, "
                                    + "failureCode=VECTOR_VALUE_INVALID",
                            MDC.get("requestId"), MDC.get("analysisId"), model.provider(), model.modelId(),
                            roundTripElapsedMs, values.size());
                    throw new EmbeddingException("Embedding provider returned an invalid vector");
                }
                return number.floatValue();
            }).toList();
            logger.info("Embedding request completed: requestId={}, analysisId={}, usage=EMBEDDING, provider={}, "
                            + "modelId={}, endpointHost={}, inputCharacters={}, roundTripMs={}, "
                            + "responseValidationMs={}, vectorDimensions={}",
                    MDC.get("requestId"), MDC.get("analysisId"), model.provider(), model.modelId(), endpointHost,
                    text.length(), roundTripElapsedMs, elapsedMs(validationStarted), vector.size());
            return vector;
        } catch (EmbeddingException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            logger.warn("Embedding response processing failed: requestId={}, analysisId={}, provider={}, modelId={}, "
                            + "stage=RESPONSE_VALIDATION, roundTripMs={}, validationMs={}, failureCode={}, "
                            + "exceptionTypes={}",
                    MDC.get("requestId"), MDC.get("analysisId"), model.provider(), model.modelId(),
                    roundTripElapsedMs, elapsedMs(validationStarted), failureCode(exception),
                    exceptionTypes(exception));
            throw new EmbeddingException("Embedding provider request failed", exception);
        }
    }

    private java.util.Optional<ResolvedModel> resolveOptionalModel() {
        long started = System.nanoTime();
        try {
            return resolver.resolve(ModelPurpose.EMBEDDING);
        } catch (RuntimeException exception) {
            logger.warn("Embedding model resolution failed: requestId={}, analysisId={}, usage=EMBEDDING, "
                            + "stage=MODEL_RESOLUTION, elapsedMs={}, failureCode={}, exceptionTypes={}",
                    MDC.get("requestId"), MDC.get("analysisId"), elapsedMs(started),
                    failureCode(exception), exceptionTypes(exception));
            throw exception;
        }
    }

    private static String modelKey(ResolvedModel model) {
        return model.provider() + ":" + (model.accountId() == null ? "" : model.accountId() + ":")
                + model.modelId();
    }

    /** Per-ingestion configuration snapshot; it does not cache credentials beyond this upload task. */
    public interface IndexingSession {
        boolean configured();
        String modelKey();
        List<Float> embed(String text);
    }

    public interface SearchSession {
        boolean configured();
        String modelKey();
        default ModelProvider provider() { return null; }
        List<Float> embed(String text);
    }

    private final class ResolvedSearchSession implements SearchSession {
        private final ResolvedModel model;

        private ResolvedSearchSession(ResolvedModel model) {
            this.model = model;
        }

        @Override public boolean configured() { return model != null; }

        @Override public String modelKey() { return model == null ? null : EmbeddingService.modelKey(model); }

        @Override public ModelProvider provider() { return model == null ? null : model.provider(); }

        @Override public List<Float> embed(String text) {
            if (model == null) throw new EmbeddingException("No EMBEDDING model is configured");
            return EmbeddingService.this.embed(text, false, model, 0);
        }
    }

    private final class ResolvedIndexingSession implements IndexingSession {
        private final ResolvedModel model;

        private ResolvedIndexingSession(ResolvedModel model) {
            this.model = model;
        }

        @Override
        public boolean configured() {
            return model != null;
        }

        @Override
        public String modelKey() {
            return model == null ? null : EmbeddingService.modelKey(model);
        }

        @Override
        public List<Float> embed(String text) {
            if (model == null) throw new EmbeddingException("No EMBEDDING model is configured");
            return EmbeddingService.this.embed(text, true, model, 0);
        }
    }

    private static long elapsedMs(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000;
    }

    private static boolean isRetryable(Throwable failure) {
        if (Thread.currentThread().isInterrupted()) return false;
        boolean retryableTlsInterruption = false;
        for (Throwable cause = failure; cause != null && cause.getCause() != cause; cause = cause.getCause()) {
            if (cause instanceof RestClientResponseException response) {
                int status = response.getStatusCode().value();
                return status == 408 || status == 429 || status >= 500;
            }
            if (cause instanceof CertificateException || cause instanceof SSLPeerUnverifiedException) return false;
            if (cause instanceof SSLHandshakeException) {
                String message = cause.getMessage();
                retryableTlsInterruption = message != null && message.toLowerCase(Locale.ROOT)
                        .contains("remote host terminated the handshake");
            }
            if (cause instanceof SocketTimeoutException || cause instanceof ConnectException) return true;
            if (cause instanceof SocketException) {
                String message = cause.getMessage();
                if (message == null) return false;
                String normalized = message.toLowerCase(Locale.ROOT);
                return normalized.contains("connection reset") || normalized.contains("connection aborted")
                        || normalized.contains("broken pipe") || normalized.contains("socket closed");
            }
        }
        return retryableTlsInterruption;
    }

    private static void sleepBeforeRetry(int failedAttempt, long requestStarted) {
        long delayMs = 100L * failedAttempt + ThreadLocalRandom.current().nextLong(0, 101);
        logger.info("Embedding retry scheduled: requestId={}, analysisId={}, failedAttempt={}, retryAttempt={}, "
                        + "backoffMs={}, elapsedMs={}", MDC.get("requestId"), MDC.get("analysisId"), failedAttempt,
                failedAttempt + 1, delayMs, elapsedMs(requestStarted));
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new EmbeddingException("Embedding retry was interrupted", exception);
        }
    }

    private static String endpointHost(String endpoint) {
        try {
            String host = URI.create(endpoint).getHost();
            return host == null ? "unavailable" : host;
        } catch (RuntimeException ignored) {
            return "unavailable";
        }
    }

    /** 只记录代理配置是否存在，不输出代理地址或其他属性值。 */
    private static boolean proxyConfigured() {
        return hasSystemProperty("http.proxyHost") || hasSystemProperty("https.proxyHost")
                || hasSystemProperty("socksProxyHost");
    }

    private static boolean explicitTrustStoreConfigured() {
        return hasSystemProperty("javax.net.ssl.trustStore");
    }

    private static boolean systemProxyDiscoveryEnabled() {
        try {
            return Boolean.parseBoolean(System.getProperty("java.net.useSystemProxies", "false"));
        } catch (SecurityException ignored) {
            return false;
        }
    }

    private static boolean hasSystemProperty(String name) {
        try {
            String value = System.getProperty(name);
            return value != null && !value.isBlank();
        } catch (SecurityException ignored) {
            return false;
        }
    }

    private static String failureCode(Throwable failure) {
        int depth = 0;
        for (Throwable cause = failure; cause != null && cause.getCause() != cause && depth++ < 12;
                cause = cause.getCause()) {
            if (cause instanceof SSLHandshakeException) return "TLS_HANDSHAKE_FAILED";
            if (cause instanceof RestClientResponseException) return "HTTP_RESPONSE_ERROR";
        }
        return "EMBEDDING_REQUEST_FAILED";
    }

    /** 返回异常类型链，不记录异常消息、请求地址、正文或响应内容。 */
    private static String exceptionTypes(Throwable failure) {
        List<String> types = new ArrayList<>();
        for (Throwable cause = failure; cause != null && cause.getCause() != cause && types.size() < 6;
                cause = cause.getCause()) {
            types.add(cause.getClass().getSimpleName());
        }
        return String.join("->", types);
    }

    private static Integer httpStatus(Throwable failure) {
        int depth = 0;
        for (Throwable cause = failure; cause != null && cause.getCause() != cause && depth++ < 12;
                cause = cause.getCause()) {
            if (cause instanceof RestClientResponseException responseException) {
                return responseException.getStatusCode().value();
            }
        }
        return null;
    }
}
