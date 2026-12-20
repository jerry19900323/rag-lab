package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.io.IOException;
import java.security.cert.CertificateException;
import java.util.List;
import java.util.Optional;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class EmbeddingServiceTest {

    @Test
    void retriesOnceAfterTemporaryTlsHandshakeInterruptionAndReturnsSameVector() {
        String endpoint = "https://embedding.example/v1/embeddings";
        ModelSelectionResolver resolver = resolver();
        RestClient.Builder clientBuilder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(clientBuilder).build();
        server.expect(requestTo(endpoint)).andExpect(method(HttpMethod.POST)).andRespond(withException(
                new IOException("transport failed", new SSLHandshakeException(
                        "Remote host terminated the handshake"))));
        server.expect(requestTo(endpoint)).andExpect(method(HttpMethod.POST)).andRespond(withSuccess(
                "{\"data\":[{\"embedding\":[0.1,0.2,0.3]}]}", MediaType.APPLICATION_JSON));

        EmbeddingService service = new EmbeddingService(resolver, clientBuilder.build());

        assertThat(service.embedForIndexing("fictional chunk")).containsExactly(0.1f, 0.2f, 0.3f);
        server.verify();
    }

    @Test
    void doesNotRetryCertificateValidationFailure() {
        String endpoint = "https://embedding.example/v1/embeddings";
        RestClient.Builder clientBuilder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(clientBuilder).build();
        server.expect(requestTo(endpoint)).andExpect(method(HttpMethod.POST)).andRespond(withException(
                new IOException("transport failed", new SSLHandshakeException("handshake failed") {
                    { initCause(new CertificateException("certificate validation failed")); }
                })));

        EmbeddingService service = new EmbeddingService(resolver(), clientBuilder.build());

        assertThatThrownBy(() -> service.embedForIndexing("fictional chunk"))
                .isInstanceOf(EmbeddingException.class);
        server.verify();
    }

    @Test
    void retriesOneTimeOnRetryableHttpFailureButDoesNotRepeatSuccessfulResponseProcessing() {
        String endpoint = "https://embedding.example/v1/embeddings";
        RestClient.Builder clientBuilder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(clientBuilder).build();
        server.expect(requestTo(endpoint)).andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        server.expect(requestTo(endpoint)).andExpect(method(HttpMethod.POST)).andRespond(withSuccess(
                "{\"data\":[{\"embedding\":[0.25,0.5]}]}", MediaType.APPLICATION_JSON));

        EmbeddingService service = new EmbeddingService(resolver(), clientBuilder.build());

        assertThat(service.embedForIndexing("fictional chunk")).containsExactly(0.25f, 0.5f);
        server.verify();
    }

    @Test
    void keepsExistingQueryEmbeddingCallSingleAttempt() {
        String endpoint = "https://embedding.example/v1/embeddings";
        RestClient.Builder clientBuilder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(clientBuilder).build();
        server.expect(requestTo(endpoint)).andExpect(method(HttpMethod.POST)).andRespond(withException(
                new IOException("transport failed", new SSLHandshakeException(
                        "Remote host terminated the handshake"))));

        EmbeddingService service = new EmbeddingService(resolver(), clientBuilder.build());

        assertThatThrownBy(() -> service.embed("fictional query"))
                .isInstanceOf(EmbeddingException.class);
        server.verify();
    }

    @Test
    void resolvesEmbeddingConfigurationOnceForAllChunksInOneIndexingSession() {
        String endpoint = "https://embedding.example/v1/embeddings";
        ModelSelectionResolver resolver = resolver();
        RestClient.Builder clientBuilder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(clientBuilder).build();
        server.expect(requestTo(endpoint)).andExpect(method(HttpMethod.POST)).andRespond(withSuccess(
                "{\"data\":[{\"embedding\":[0.1,0.2]}]}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(endpoint)).andExpect(method(HttpMethod.POST)).andRespond(withSuccess(
                "{\"data\":[{\"embedding\":[0.3,0.4]}]}", MediaType.APPLICATION_JSON));
        EmbeddingService service = new EmbeddingService(resolver, clientBuilder.build());

        EmbeddingService.IndexingSession session = service.openIndexingSession();

        assertThat(session.configured()).isTrue();
        assertThat(session.modelKey()).isEqualTo("OPENAI:test-embedding");
        assertThat(session.embed("first chunk")).containsExactly(0.1f, 0.2f);
        assertThat(session.embed("second chunk")).containsExactly(0.3f, 0.4f);
        verify(resolver, times(1)).resolve(ModelPurpose.EMBEDDING);
        server.verify();
    }

    private static ModelSelectionResolver resolver() {
        ModelSelectionResolver resolver = mock(ModelSelectionResolver.class);
        ResolvedModel model = new ResolvedModel(ModelPurpose.EMBEDDING, ModelProvider.OPENAI,
                "test-embedding", "test-key", null, "https://embedding.example/v1");
        when(resolver.resolve(ModelPurpose.EMBEDDING)).thenReturn(Optional.of(model));
        return resolver;
    }
}
