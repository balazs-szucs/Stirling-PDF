package stirling.software.SPDF.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import lombok.RequiredArgsConstructor;

/**
 * Registers {@link MultipartUploadSizeErrorInterceptor} on the container {@code /error} dispatch.
 */
@Configuration
@RequiredArgsConstructor
public class MultipartErrorConfig implements WebMvcConfigurer {

    private final MultipartUploadSizeErrorInterceptor multipartUploadSizeErrorInterceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(multipartUploadSizeErrorInterceptor).addPathPatterns("/error");
    }
}
