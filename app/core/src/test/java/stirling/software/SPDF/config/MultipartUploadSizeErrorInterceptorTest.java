package stirling.software.SPDF.config;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;

import jakarta.servlet.RequestDispatcher;

import stirling.software.SPDF.exception.GlobalExceptionHandler;

import tools.jackson.databind.ObjectMapper;

class MultipartUploadSizeErrorInterceptorTest {

    private MultipartUploadSizeErrorInterceptor interceptor(GlobalExceptionHandler handler) {
        return new MultipartUploadSizeErrorInterceptor(handler, new ObjectMapper());
    }

    private GlobalExceptionHandler stubHandler() {
        GlobalExceptionHandler handler = mock(GlobalExceptionHandler.class);
        ProblemDetail body =
                ProblemDetail.forStatusAndDetail(HttpStatus.CONTENT_TOO_LARGE, "too big");
        when(handler.handleMaxUploadSize(any(MaxUploadSizeExceededException.class), any()))
                .thenAnswer(
                        inv -> {
                            assertEquals(
                                    1024L,
                                    ((MaxUploadSizeExceededException) inv.getArgument(0))
                                            .getMaxUploadSize());
                            assertEquals(
                                    "/api/v1/general/merge-pdfs",
                                    ((jakarta.servlet.http.HttpServletRequest) inv.getArgument(1))
                                            .getRequestURI());
                            return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).body(body);
                        });
        return handler;
    }

    @Test
    void sizeLimitError_writes413AndBlocksDefaultHandling() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRequestURI("/error");
        request.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, "/api/v1/general/merge-pdfs");
        request.setAttribute(
                RequestDispatcher.ERROR_EXCEPTION,
                new MultipartException(
                        "Failed to parse multipart servlet request",
                        new IllegalStateException("max file size exceeded: 1024")));
        MockHttpServletResponse response = new MockHttpServletResponse();

        boolean proceed = interceptor(stubHandler()).preHandle(request, response, new Object());

        assertFalse(proceed);
        assertEquals(HttpStatus.CONTENT_TOO_LARGE.value(), response.getStatus());
        assertEquals("application/problem+json", response.getContentType());
        assertTrue(response.getContentAsString().contains("too big"));
    }

    @Test
    void nonSizeError_passesThroughToDefaultHandling() throws Exception {
        MultipartUploadSizeErrorInterceptor interceptor =
                interceptor(mock(GlobalExceptionHandler.class));
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRequestURI("/error");
        request.setAttribute(RequestDispatcher.ERROR_EXCEPTION, new IllegalStateException("boom"));
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertTrue(interceptor.preHandle(request, response, new Object()));
        assertEquals(200, response.getStatus());
    }

    @Test
    void noErrorAttribute_passesThrough() throws Exception {
        MultipartUploadSizeErrorInterceptor interceptor =
                interceptor(mock(GlobalExceptionHandler.class));
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertTrue(interceptor.preHandle(request, response, new Object()));
    }
}
