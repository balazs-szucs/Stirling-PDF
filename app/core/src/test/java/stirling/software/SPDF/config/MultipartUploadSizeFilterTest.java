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

import jakarta.servlet.FilterChain;

import stirling.software.SPDF.exception.GlobalExceptionHandler;

import tools.jackson.databind.ObjectMapper;

class MultipartUploadSizeFilterTest {

    private GlobalExceptionHandler stubHandler() {
        GlobalExceptionHandler handler = mock(GlobalExceptionHandler.class);
        ProblemDetail body =
                ProblemDetail.forStatusAndDetail(HttpStatus.CONTENT_TOO_LARGE, "too big");
        body.setProperty("maxSizeBytes", 1024L);
        when(handler.handleMaxUploadSize(any(MaxUploadSizeExceededException.class), any()))
                .thenReturn(ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).body(body));
        return handler;
    }

    @Test
    void sizeLimitFailure_isWrittenAs413ProblemDetail() throws Exception {
        MultipartUploadSizeFilter filter =
                new MultipartUploadSizeFilter(stubHandler(), new ObjectMapper());
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRequestURI("/api/v1/general/merge-pdfs");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain =
                (req, res) -> {
                    throw new MultipartException(
                            "Failed to parse multipart servlet request",
                            new IllegalStateException("max file size exceeded: 1024"));
                };

        filter.doFilter(request, response, chain);

        assertEquals(HttpStatus.CONTENT_TOO_LARGE.value(), response.getStatus());
        assertEquals("application/problem+json", response.getContentType());
        assertTrue(response.getContentAsString().contains("too big"));
    }

    @Test
    void malformedMultipart_propagatesUnchanged() {
        MultipartUploadSizeFilter filter =
                new MultipartUploadSizeFilter(stubHandler(), new ObjectMapper());
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        MultipartException failure =
                new MultipartException(
                        "Failed to parse multipart servlet request",
                        new IllegalStateException("not a size failure"));
        FilterChain chain =
                (req, res) -> {
                    throw failure;
                };

        MultipartException thrown =
                assertThrows(
                        MultipartException.class, () -> filter.doFilter(request, response, chain));
        assertSame(failure, thrown);
    }

    @Test
    void successfulChain_passesThrough() throws Exception {
        MultipartUploadSizeFilter filter =
                new MultipartUploadSizeFilter(stubHandler(), new ObjectMapper());
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (req, res) -> ((MockHttpServletResponse) res).setStatus(201);

        filter.doFilter(request, response, chain);

        assertEquals(201, response.getStatus());
    }
}
