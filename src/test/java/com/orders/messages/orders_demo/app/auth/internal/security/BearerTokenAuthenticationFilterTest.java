package com.orders.messages.orders_demo.app.auth.internal.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import com.orders.messages.orders_demo.app.auth.api.AuthenticatedUser;
import com.orders.messages.orders_demo.app.auth.internal.UserRole;
import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenService;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidAccessTokenException;

import jakarta.servlet.FilterChain;

@ExtendWith(MockitoExtension.class)
class BearerTokenAuthenticationFilterTest {
    private static final String RAW_TOKEN = "valid-access-token";

    @Mock
    private AccessTokenService accessTokenService;
    @Mock
    private FilterChain filterChain;

    private BearerTokenAuthenticationFilter bearerTokenAuthenticationFilter;
    private MockHttpServletRequest httpRequest;
    private MockHttpServletResponse httpResponse;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        bearerTokenAuthenticationFilter = new BearerTokenAuthenticationFilter(accessTokenService);
        httpRequest = new MockHttpServletRequest();
        httpResponse = new MockHttpServletResponse();
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void doFilter_WhenAuthorizationHeaderIsMissing_ShouldContinueWithoutAuthenticating() throws Exception {
        bearerTokenAuthenticationFilter.doFilter(httpRequest, httpResponse, filterChain);

        verify(filterChain).doFilter(httpRequest, httpResponse);
        verifyNoInteractions(accessTokenService);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = { "Basic credentials", "Bearer", "", "Token credentials" })
    void doFilter_WhenAuthorizationHeaderDoesNotUseBearerPrefix_ShouldContinueWithoutAuthenticating(
            String authorizationHeader) throws Exception {
        httpRequest.addHeader(HttpHeaders.AUTHORIZATION, authorizationHeader);

        bearerTokenAuthenticationFilter.doFilter(httpRequest, httpResponse, filterChain);

        verify(filterChain).doFilter(httpRequest, httpResponse);
        verifyNoInteractions(accessTokenService);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @ParameterizedTest
    @EnumSource(UserRole.class)
    void doFilter_WhenTokenIsValid_ShouldRegisterIdentityAndRoleBeforeContinuing(UserRole userRole) throws Exception {
        var authenticatedUser = new AuthenticatedUser(
                UUID.randomUUID(), UUID.randomUUID(), "account@example.com", userRole, true);
        httpRequest.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + RAW_TOKEN);
        when(accessTokenService.authenticate(RAW_TOKEN)).thenReturn(authenticatedUser);
        doAnswer(invocation -> {
            Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
            assertThat(authentication).isNotNull();
            assertThat(authentication.isAuthenticated()).isTrue();
            assertThat(authentication.getPrincipal()).isSameAs(authenticatedUser);
            assertThat(authentication.getCredentials()).isNull();
            assertThat(authentication.getAuthorities()).extracting(GrantedAuthority::getAuthority)
                    .containsExactly("ROLE_" + userRole.name());
            return null;
        }).when(filterChain).doFilter(httpRequest, httpResponse);

        bearerTokenAuthenticationFilter.doFilter(httpRequest, httpResponse, filterChain);

        verify(accessTokenService).authenticate(RAW_TOKEN);
        verify(filterChain).doFilter(httpRequest, httpResponse);
    }

    @Test
    void doFilter_WhenTokenIsInvalid_ShouldReturn401WithoutContinuing() throws Exception {
        httpRequest.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + RAW_TOKEN);
        when(accessTokenService.authenticate(RAW_TOKEN)).thenThrow(new InvalidAccessTokenException());

        bearerTokenAuthenticationFilter.doFilter(httpRequest, httpResponse, filterChain);

        assertThat(httpResponse.getStatus()).isEqualTo(401);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verifyNoInteractions(filterChain);
    }

    @Test
    void doFilter_WhenBearerTokenIsEmpty_ShouldRejectWithoutContinuing() throws Exception {
        httpRequest.addHeader(HttpHeaders.AUTHORIZATION, "Bearer ");
        when(accessTokenService.authenticate("")).thenThrow(new InvalidAccessTokenException());

        bearerTokenAuthenticationFilter.doFilter(httpRequest, httpResponse, filterChain);

        assertThat(httpResponse.getStatus()).isEqualTo(401);
        verify(accessTokenService).authenticate("");
        verifyNoInteractions(filterChain);
    }

    @Test
    void doFilter_WhenAuthenticationFailsUnexpectedly_ShouldPropagateOriginalFailure() {
        var databaseFailure = new DataAccessResourceFailureException("Token database is unavailable.");
        httpRequest.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + RAW_TOKEN);
        when(accessTokenService.authenticate(RAW_TOKEN)).thenThrow(databaseFailure);

        assertThatThrownBy(() -> bearerTokenAuthenticationFilter.doFilter(httpRequest, httpResponse, filterChain))
                .isSameAs(databaseFailure);

        verifyNoInteractions(filterChain);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void doFilter_WhenDownstreamThrowsInvalidAccessToken_ShouldNotHandleItAsAuthenticationFailure() throws Exception {
        var authenticatedUser = new AuthenticatedUser(
                UUID.randomUUID(), UUID.randomUUID(), "account@example.com", UserRole.CUSTOMER, true);
        var downstreamFailure = new InvalidAccessTokenException();
        httpRequest.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + RAW_TOKEN);
        when(accessTokenService.authenticate(RAW_TOKEN)).thenReturn(authenticatedUser);
        doThrow(downstreamFailure).when(filterChain).doFilter(httpRequest, httpResponse);

        assertThatThrownBy(() -> bearerTokenAuthenticationFilter.doFilter(httpRequest, httpResponse, filterChain))
                .isSameAs(downstreamFailure);

        assertThat(httpResponse.getStatus()).isEqualTo(200);
    }
}
