package stirling.software.proprietary.security.controller.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.quarkus.security.ForbiddenException;

import stirling.software.common.model.ApplicationProperties;
import stirling.software.common.model.enumeration.Role;
import stirling.software.common.security.SecurityContextHolder;
import stirling.software.common.security.SimpleGrantedAuthority;
import stirling.software.common.security.UsernamePasswordAuthenticationToken;
import stirling.software.proprietary.security.PrincipalPolicy;
import stirling.software.proprietary.security.database.repository.UserRepository;
import stirling.software.proprietary.security.model.ApiKeyAuthenticationToken;
import stirling.software.proprietary.security.repository.TeamRepository;
import stirling.software.proprietary.security.service.EmailService;
import stirling.software.proprietary.security.service.LoginAttemptService;
import stirling.software.proprietary.security.service.LoginLandingService;
import stirling.software.proprietary.security.service.TeamMembershipService;
import stirling.software.proprietary.security.service.UserService;
import stirling.software.proprietary.security.session.SessionPersistentRegistry;
import stirling.software.proprietary.service.OrgOwnerService;
import stirling.software.proprietary.service.UserLicenseSettingsService;
import stirling.software.proprietary.testsupport.MockEnvironment;
import stirling.software.proprietary.testsupport.forkb.Interceptors;

/** Legacy reveal/rotate endpoints must reject API-key principals with 403 in self-hosted/core. */
class LegacyApiKeyEndpointAuthorizationTest {

    private UserService userService;
    private UserController secured;

    @BeforeEach
    void setUp() {
        userService = mock(UserService.class);
        UserController controller =
                new UserController(
                        userService,
                        mock(SessionPersistentRegistry.class),
                        new ApplicationProperties(),
                        mock(TeamRepository.class),
                        mock(UserRepository.class),
                        Optional.of(mock(EmailService.class)),
                        mock(UserLicenseSettingsService.class),
                        mock(LoginAttemptService.class),
                        mock(TeamMembershipService.class),
                        mock(OrgOwnerService.class),
                        mock(LoginLandingService.class),
                        new MockEnvironment());
        secured =
                Interceptors.proxy(
                        UserController.class,
                        controller,
                        Interceptors.preAuthorize(
                                Map.of("principalPolicy", new PrincipalPolicy())));
    }

    @AfterEach
    void clearAuth() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("an API-key principal gets 403 on reveal and rotate")
    void apiKeyPrincipalCannotRevealOrRotate() {
        SecurityContextHolder.getContext()
                .setAuthentication(
                        new ApiKeyAuthenticationToken(
                                "alice",
                                "sk_raw",
                                List.of(new SimpleGrantedAuthority(Role.USER.getRoleId()))));

        assertThatThrownBy(secured::getApiKey).isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(secured::updateApiKey).isInstanceOf(ForbiddenException.class);
        verify(userService, never()).getApiKeyForUser(org.mockito.ArgumentMatchers.anyString());
        verify(userService, never()).refreshApiKeyForUser(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    @DisplayName("a human user can still reveal their key")
    void humanCanReveal() {
        SecurityContextHolder.getContext()
                .setAuthentication(
                        new UsernamePasswordAuthenticationToken(
                                "alice",
                                "pw",
                                List.of(new SimpleGrantedAuthority(Role.USER.getRoleId()))));
        when(userService.getApiKeyForUser("alice")).thenReturn("api-123");

        assertThat(secured.getApiKey().getBody()).containsEntry("apiKey", "api-123");
    }
}
