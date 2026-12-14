package stirling.software.saas.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.quarkus.security.ForbiddenException;

import jakarta.interceptor.InvocationContext;

import stirling.software.common.model.enumeration.Role;
import stirling.software.common.security.Authentication;
import stirling.software.common.security.PreAuthorizeInterceptor;
import stirling.software.common.security.SecurityContextHolder;
import stirling.software.common.security.SimpleGrantedAuthority;
import stirling.software.common.security.UsernamePasswordAuthenticationToken;
import stirling.software.proprietary.security.PrincipalPolicy;
import stirling.software.proprietary.security.controller.api.UserController;
import stirling.software.proprietary.security.model.ApiKeyAuthenticationToken;
import stirling.software.saas.test.ReflectionTestUtils;

/**
 * Legacy reveal/rotate endpoints in the SaaS flavor still evaluate their @PreAuthorize expression
 * against the SaaS principal types: API-key principals must get 403, humans must pass.
 */
class ApiKeyLegacyEndpointAuthorizationTest {

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("API-key principal is denied on get-api-key and update-api-key")
    void apiKeyPrincipalDenied() throws Exception {
        Authentication auth =
                new ApiKeyAuthenticationToken(
                        "alice",
                        "sk_raw",
                        List.of(new SimpleGrantedAuthority(Role.USER.getRoleId())));

        assertThat(allowed(UserController.class.getMethod("getApiKey"), auth)).isFalse();
        assertThat(allowed(UserController.class.getMethod("updateApiKey"), auth)).isFalse();
    }

    @Test
    @DisplayName("human principal passes both legacy key management rules")
    void humanPrincipalAllowed() throws Exception {
        Authentication auth =
                new UsernamePasswordAuthenticationToken(
                        "alice", "pw", List.of(new SimpleGrantedAuthority(Role.USER.getRoleId())));

        assertThat(allowed(UserController.class.getMethod("getApiKey"), auth)).isTrue();
        assertThat(allowed(UserController.class.getMethod("updateApiKey"), auth)).isTrue();
    }

    private boolean allowed(Method method, Authentication auth) throws Exception {
        SecurityContextHolder.getContext().setAuthentication(auth);
        InvocationContext ctx = mock(InvocationContext.class);
        when(ctx.getMethod()).thenReturn(method);
        when(ctx.getParameters()).thenReturn(new Object[0]);
        when(ctx.getInterceptorBindings()).thenReturn(Set.of());
        when(ctx.proceed()).thenReturn("proceeded");
        PreAuthorizeInterceptor interceptor = new PreAuthorizeInterceptor();
        Field beans = PreAuthorizeInterceptor.class.getDeclaredField("beansByName");
        beans.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) beans.get(interceptor);
        map.put("principalPolicy", new PrincipalPolicy());
        try {
            return "proceeded".equals(ReflectionTestUtils.invokeMethod(interceptor, "check", ctx));
        } catch (ForbiddenException e) {
            return false;
        }
    }
}
