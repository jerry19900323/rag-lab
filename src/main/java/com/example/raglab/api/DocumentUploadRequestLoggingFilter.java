package com.example.raglab.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** 为文档上传及预览请求建立关联 ID，并记录 HTTP 请求是否完整结束。 */
@Component
public class DocumentUploadRequestLoggingFilter extends OncePerRequestFilter {

    private static final Logger logger = LoggerFactory.getLogger(DocumentUploadRequestLoggingFilter.class);

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return !"POST".equalsIgnoreCase(request.getMethod())
                || !(path.endsWith("/api/documents/index") || path.endsWith("/api/documents/preview"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String requestId = UUID.randomUUID().toString();
        String previousRequestId = MDC.get("requestId");
        long startedNanos = System.nanoTime();
        MDC.put("requestId", requestId);
        logger.info("Document upload HTTP request received: requestId={}, method={}, path={}, "
                        + "contentLengthBytes={}, contentType={}",
                requestId, request.getMethod(), request.getRequestURI(), request.getContentLengthLong(),
                request.getContentType());
        try {
            filterChain.doFilter(request, response);
        } catch (IOException | ServletException | RuntimeException exception) {
            logger.error("Document upload HTTP request escaped handler: requestId={}, path={}, "
                            + "exceptionType={}, rootCauseType={}, elapsedMs={}",
                    requestId, request.getRequestURI(), exception.getClass().getSimpleName(),
                    rootCause(exception).getClass().getSimpleName(), elapsedMs(startedNanos));
            throw exception;
        } finally {
            logger.info("Document upload HTTP request finished: requestId={}, path={}, httpStatus={}, "
                            + "elapsedMs={}, outcome={}",
                    requestId, request.getRequestURI(), response.getStatus(), elapsedMs(startedNanos),
                    response.getStatus() < 400 ? "SUCCESS" : "HTTP_ERROR");
            if (previousRequestId == null) MDC.remove("requestId");
            else MDC.put("requestId", previousRequestId);
        }
    }

    private Throwable rootCause(Throwable exception) {
        Throwable current = exception;
        while (current.getCause() != null && current.getCause() != current) current = current.getCause();
        return current;
    }

    private long elapsedMs(long startedNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
    }
}
