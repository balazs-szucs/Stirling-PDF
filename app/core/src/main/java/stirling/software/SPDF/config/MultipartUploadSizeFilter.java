package stirling.software.SPDF.config;

import java.io.IOException;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import stirling.software.SPDF.exception.GlobalExceptionHandler;

import tools.jackson.databind.ObjectMapper;

/**
 * Translates multipart size-limit failures raised before the dispatcher reaches its exception
 * resolvers into the intended 413 ProblemDetail.
 *
 * <p>{@code DispatcherServlet.checkMultipart} resolves the multipart request before handler
 * execution and outside the try block guarded by {@code HandlerExceptionResolver}s, so an oversized
 * upload surfaces as Spring's {@link MultipartException} (wrapping the container's size-limit
 * exception) and propagates to the container, whose Boot-default error body reports 400. A
 * {@code @RestControllerAdvice} handler for it therefore never runs on this path. This filter sits
 * around the dispatcher, recognizes the size-limit causal chain, and writes the same 413
 * ProblemDetail {@code GlobalExceptionHandler.handleMaxUploadSize} produces for {@link
 * MaxUploadSizeExceededException}. All other failures propagate unchanged.
 */
@Slf4j
@RequiredArgsConstructor
public class MultipartUploadSizeFilter extends OncePerRequestFilter {

    private final GlobalExceptionHandler exceptionHandler;
    private final ObjectMapper objectMapper;

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        try {
            filterChain.doFilter(request, response);
        } catch (Exception ex) {
            Long limit = GlobalExceptionHandler.uploadSizeLimitBytes(ex);
            boolean multipartFailure = hasCause(ex, MultipartException.class);
            if (limit == null || (!multipartFailure && !(ex instanceof MultipartException))) {
                throw ex;
            }
            if (response.isCommitted()) {
                log.warn(
                        "Upload size limit exceeded at {} but response already committed",
                        request.getRequestURI());
                throw ex;
            }
            log.warn(
                    "Upload size limit exceeded at {} (limit={} bytes) - responding 413",
                    request.getRequestURI(),
                    limit);
            ResponseEntity<ProblemDetail> problem =
                    exceptionHandler.handleMaxUploadSize(
                            new MaxUploadSizeExceededException(limit, ex), request);
            response.setStatus(HttpStatus.CONTENT_TOO_LARGE.value());
            response.setContentType("application/problem+json");
            objectMapper.writeValue(response.getOutputStream(), problem.getBody());
        }
    }

    private static boolean hasCause(Throwable throwable, Class<? extends Throwable> type) {
        java.util.Set<Throwable> seen =
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (Throwable current = throwable;
                current != null && seen.add(current);
                current = current.getCause()) {
            if (type.isInstance(current)) {
                return true;
            }
        }
        return false;
    }
}
