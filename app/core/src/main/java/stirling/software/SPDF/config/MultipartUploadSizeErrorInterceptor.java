package stirling.software.SPDF.config;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.HandlerInterceptor;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import stirling.software.SPDF.exception.GlobalExceptionHandler;

import tools.jackson.databind.ObjectMapper;

/**
 * Rewrites the container error dispatch for multipart size-limit failures into the intended 413
 * ProblemDetail.
 *
 * <p>With the embedded Jetty container, an oversized multipart body is rejected while Jetty parses
 * the request, before any servlet filter or the dispatcher runs, and Jetty error-dispatches to
 * {@code /error}. Spring's {@code @RestControllerAdvice} therefore never sees the failure and
 * Boot's default error body reports 400. This interceptor runs on the {@code /error} dispatch: when
 * the error exception chain is an upload size-limit failure it answers with the same 413
 * ProblemDetail {@code GlobalExceptionHandler.handleMaxUploadSize} produces, and otherwise returns
 * {@code true} so Boot's default error handling is untouched.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MultipartUploadSizeErrorInterceptor implements HandlerInterceptor {

    private final GlobalExceptionHandler exceptionHandler;
    private final ObjectMapper objectMapper;

    @Override
    public boolean preHandle(
            HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        Object error = request.getAttribute(RequestDispatcher.ERROR_EXCEPTION);
        if (!(error instanceof Throwable throwable)) {
            return true;
        }
        Long limit = GlobalExceptionHandler.uploadSizeLimitBytes(throwable);
        if (limit == null) {
            return true;
        }
        log.warn(
                "Upload size limit exceeded at {} (limit={} bytes) - responding 413 from /error",
                request.getRequestURI(),
                limit);
        HttpServletRequest effectiveRequest = withOriginalUri(request);
        ResponseEntity<ProblemDetail> problem =
                exceptionHandler.handleMaxUploadSize(
                        new MaxUploadSizeExceededException(limit, throwable), effectiveRequest);
        response.setStatus(HttpStatus.CONTENT_TOO_LARGE.value());
        response.setContentType("application/problem+json");
        objectMapper.writeValue(response.getOutputStream(), problem.getBody());
        return false;
    }

    private static HttpServletRequest withOriginalUri(HttpServletRequest request) {
        Object originalUri = request.getAttribute(RequestDispatcher.ERROR_REQUEST_URI);
        if (!(originalUri instanceof String uri) || uri.isBlank()) {
            return request;
        }
        return new HttpServletRequestWrapper(request) {
            @Override
            public String getRequestURI() {
                return uri;
            }
        };
    }
}
