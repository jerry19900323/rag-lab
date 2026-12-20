package com.example.raglab.api;

import com.example.raglab.application.DocumentIndexingConflictException;
import com.example.raglab.application.DocumentDeletionConflictException;
import com.example.raglab.application.DocumentMetadataDeleteException;
import com.example.raglab.application.AdminRequiredException;
import com.example.raglab.application.ModelCatalogException;
import com.example.raglab.application.EmbeddingException;
import com.example.raglab.application.ChatCompletionException;
import com.example.raglab.application.ModelConfigurationUnavailableException;
import com.example.raglab.application.ModelConnectionNotFoundException;
import com.example.raglab.application.ModelConnectionDeleteException;
import com.example.raglab.application.DocumentNotFoundException;
import com.example.raglab.application.KnowledgeBaseNotFoundException;
import com.example.raglab.application.KnowledgeBaseConflictException;
import com.example.raglab.application.InvalidCaptchaException;
import com.example.raglab.application.InvalidCredentialsException;
import com.example.raglab.application.AccessDeniedException;
import com.example.raglab.application.DepartmentNotFoundException;
import com.example.raglab.application.UserNotFoundException;
import com.example.raglab.application.ManagementConflictException;
import com.example.raglab.application.EvaluationQueueFullException;
import com.example.raglab.application.DocumentIndexJobNotFoundException;
import com.example.raglab.application.DocumentIndexQueueFullException;
import com.example.raglab.infrastructure.elasticsearch.ChunkStoreException;
import com.example.raglab.infrastructure.elasticsearch.ChunkDeleteException;
import com.example.raglab.infrastructure.elasticsearch.ChunkSearchException;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/** Converts expected input failures into consistent client-facing responses. */
@RestControllerAdvice
public class ApiExceptionHandler {
    private static final Logger logger = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(EvaluationQueueFullException.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public Map<String, String> handleEvaluationQueueFull(EvaluationQueueFullException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    @ResponseStatus(HttpStatus.PAYLOAD_TOO_LARGE)
    public Map<String, String> handleUploadTooLarge(MaxUploadSizeExceededException exception) {
        return Map.of("error", "Upload exceeds the 50 MB file or 51 MB request limit");
    }

    @ExceptionHandler(DocumentIndexJobNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> handleIndexJobNotFound(DocumentIndexJobNotFoundException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(DocumentIndexQueueFullException.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public Map<String, String> handleIndexQueueFull(DocumentIndexQueueFullException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(AccessDeniedException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public Map<String, String> handleAccessDenied(AccessDeniedException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler({DepartmentNotFoundException.class, UserNotFoundException.class})
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> handleManagementNotFound(RuntimeException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(ManagementConflictException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> handleManagementConflict(ManagementConflictException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(com.example.raglab.application.EvaluationPolicyConflictException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String,String> handleEvaluationPolicyConflict(com.example.raglab.application.EvaluationPolicyConflictException exception){
        return Map.of("error",exception.getMessage());
    }

    @ExceptionHandler(AdminRequiredException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public Map<String, String> handleAdminRequired(AdminRequiredException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(ModelConnectionNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> handleModelConnectionNotFound(ModelConnectionNotFoundException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(ModelConnectionDeleteException.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public Map<String, String> handleModelConnectionDeleteFailure(ModelConnectionDeleteException exception) {
        return Map.of("error", "The model connection could not be deleted; retry the request");
    }

    @ExceptionHandler(ModelCatalogException.class)
    @ResponseStatus(HttpStatus.BAD_GATEWAY)
    public Map<String, String> handleModelCatalogFailure(ModelCatalogException exception) {
        return Map.of("error", "The provider model list could not be loaded");
    }

    @ExceptionHandler(EmbeddingException.class)
    @ResponseStatus(HttpStatus.BAD_GATEWAY)
    public Map<String, String> handleEmbeddingFailure(EmbeddingException exception) {
        logDocumentRequestFailure("EMBEDDING", exception);
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(ChatCompletionException.class)
    @ResponseStatus(HttpStatus.BAD_GATEWAY)
    public Map<String, String> handleChatCompletionFailure(ChatCompletionException exception) {
        logger.warn("Returning HTTP 502 for model request failure: error={}", exception.getMessage());
        logDocumentRequestFailure("DOCUMENT_ANALYSIS_MODEL", exception);
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(ModelConfigurationUnavailableException.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public Map<String, String> handleModelConfigurationUnavailable(ModelConfigurationUnavailableException exception) {
        logDocumentRequestFailure("MODEL_CONFIGURATION", exception);
        return Map.of("error", exception.getMessage());
    }

    /** Reports document validation failures as HTTP 400 responses. */
    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> handleInvalidInput(IllegalArgumentException exception) {
        logDocumentRequestFailure("REQUEST_VALIDATION_OR_DOCUMENT_PARSE", exception);
        return Map.of("error", exception.getMessage());
    }

    /** Reports downstream indexing failures without exposing Elasticsearch internals. */
    @ExceptionHandler(ChunkStoreException.class)
    @ResponseStatus(HttpStatus.BAD_GATEWAY)
    public Map<String, String> handleChunkStoreFailure(ChunkStoreException exception) {
        logDocumentRequestFailure("SEARCH_INDEX_WRITE", exception);
        return Map.of("error", "The document could not be stored in the search index");
    }

    @ExceptionHandler(ChunkDeleteException.class)
    @ResponseStatus(HttpStatus.BAD_GATEWAY)
    public Map<String, String> handleChunkDeleteFailure(ChunkDeleteException exception) {
        return Map.of("error", "The document could not be deleted from the search index");
    }

    @ExceptionHandler(DocumentMetadataDeleteException.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public Map<String, String> handleDocumentMetadataDeleteFailure(DocumentMetadataDeleteException exception) {
        return Map.of("error", "The document metadata could not be deleted; retry the request");
    }

    @ExceptionHandler(ChunkSearchException.class)
    @ResponseStatus(HttpStatus.BAD_GATEWAY)
    public Map<String, String> handleChunkSearchFailure(ChunkSearchException exception) {
        return Map.of("error", "The search index could not be queried");
    }

    /** Reports concurrent updates of the same logical document as a conflict. */
    @ExceptionHandler(DocumentIndexingConflictException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> handleIndexingConflict(DocumentIndexingConflictException exception) {
        logDocumentRequestFailure("DOCUMENT_LOCK", exception);
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(DocumentDeletionConflictException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> handleDeletionConflict(DocumentDeletionConflictException exception) {
        return Map.of("error", exception.getMessage());
    }

    /** Reports unknown logical document identifiers. */
    @ExceptionHandler(DocumentNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> handleDocumentNotFound(DocumentNotFoundException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(KnowledgeBaseNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> handleKnowledgeBaseNotFound(KnowledgeBaseNotFoundException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(KnowledgeBaseConflictException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> handleKnowledgeBaseConflict(KnowledgeBaseConflictException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(InvalidCaptchaException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> handleInvalidCaptcha(InvalidCaptchaException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(InvalidCredentialsException.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    public Map<String, String> handleInvalidCredentials(InvalidCredentialsException exception) {
        return Map.of("error", exception.getMessage());
    }

    private void logDocumentRequestFailure(String stage, RuntimeException exception) {
        String requestId = MDC.get("requestId");
        if (requestId == null || requestId.isBlank()) return;
        if (exception instanceof EmbeddingException) {
            // EmbeddingService 已记录不含异常消息和请求地址的诊断信息。
            logger.error("Document request mapped to error response: requestId={}, stage={}, exceptionType={}",
                    requestId, stage, exception.getClass().getSimpleName());
        } else {
            logger.error("Document request mapped to error response: requestId={}, stage={}, exceptionType={}",
                    requestId, stage, exception.getClass().getSimpleName(), exception);
        }
    }
}
