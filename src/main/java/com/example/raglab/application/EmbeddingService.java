package com.example.raglab.application;

import java.time.Duration;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.net.ssl.SSLHandshakeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

/** Calls the configured text embedding model for both indexing and search. */
@Service
public class EmbeddingService {
    private static final Logger logger = LoggerFactory.getLogger(EmbeddingService.class);

    private final ModelSelectionResolver resolver;
    private final RestClient client;

    public EmbeddingService(ModelSelectionResolver resolver) {
        this.resolver = resolver;
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory();
        factory.setReadTimeout(Duration.ofSeconds(30));
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    public boolean configured() { return resolver.resolve(ModelPurpose.EMBEDDING).isPresent(); }

    public String modelKey() {
        ResolvedModel model = resolver.resolve(ModelPurpose.EMBEDDING).orElseThrow();
        return model.provider() + ":" + (model.accountId() == null ? "" : model.accountId() + ":") + model.modelId();
    }

    public List<Float> embed(String text) {
        long resolutionStarted = System.nanoTime();
        ResolvedModel model;
        try {
            model = resolver.resolve(ModelPurpose.EMBEDDING)
                    .orElseThrow(() -> new EmbeddingException("No EMBEDDING model is configured"));
        } catch (RuntimeException exception) {
            logger.warn("Embedding model resolution failed: requestId={}, analysisId={}, usage=EMBEDDING, "
                            + "stage=MODEL_RESOLUTION, elapsedMs={}, failureCode={}, exceptionTypes={}",
                    MDC.get("requestId"), MDC.get("analysisId"), elapsedMs(resolutionStarted),
                    failureCode(exception), exceptionTypes(exception));
            throw exception;
        }
        long resolutionElapsedMs = elapsedMs(resolutionStarted);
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
        long requestStarted = System.nanoTime();
        logger.info("Embedding request started: requestId={}, analysisId={}, usage=EMBEDDING, provider={}, "
                        + "modelId={}, endpointHost={}, inputCharacters={}, modelResolutionMs={}, "
                        + "applicationAttempt=1, proxyConfigured={}, systemProxyDiscoveryEnabled={}, "
                        + "explicitTrustStoreConfigured={}",
                MDC.get("requestId"), MDC.get("analysisId"), model.provider(), model.modelId(), endpointHost,
                text.length(), resolutionElapsedMs, proxyConfigured(), systemProxyDiscoveryEnabled(),
                explicitTrustStoreConfigured());
        Map<?, ?> response;
        try {
            response = client.post().uri(endpoint)
                    .headers(headers -> headers.setBearerAuth(model.apiKey()))
                    .body(Map.of("model", model.modelId(), "input", text))
                    .retrieve().body(Map.class);
        } catch (RuntimeException exception) {
            logger.warn("Embedding request failed: requestId={}, analysisId={}, usage=EMBEDDING, provider={}, "
                            + "modelId={}, endpointHost={}, stage=HTTP_REQUEST, elapsedMs={}, "
                            + "failureCode={}, exceptionTypes={}, httpStatus={}",
                    MDC.get("requestId"), MDC.get("analysisId"), model.provider(), model.modelId(), endpointHost,
                    elapsedMs(requestStarted), failureCode(exception), exceptionTypes(exception), httpStatus(exception));
            if (exception instanceof EmbeddingException embeddingException) throw embeddingException;
            throw new EmbeddingException("Embedding provider request failed", exception);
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

    private static long elapsedMs(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000;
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
