package com.jp.elearningjp.config;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class SecurityConfigBearerTokenResolverTest {

    private final BearerTokenResolver resolver = new SecurityConfig(
            Mockito.mock(CustomJwtDecoder.class),
            Mockito.mock(JwtAuthenticationEntryPoint.class),
            ""
    ).bearerTokenResolver();

    @Test
    void shouldIgnoreExpiredBearerHeaderOnPublicAuthPostEndpoints() {
        for (String path : new String[]{
                "/api/v1/auth/refresh",
                "/api/v1/auth/login",
                "/api/v1/auth/google",
                "/api/v1/auth/logout",
                "/api/v1/auth/register",
                "/api/v1/auth/introspect",
                "/api/v1/auth/forgot-password",
                "/api/v1/auth/reset-password"
        }) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", path);
            req.setServletPath(path);
            req.addHeader("Authorization", "Bearer expired-token");
            assertNull(resolver.resolve(req), "Must skip Bearer header on POST " + path);
        }
    }

    @Test
    void shouldStillResolveBearerHeaderOnProtectedEndpoints() {
        MockHttpServletRequest walletReq = new MockHttpServletRequest("GET", "/api/v1/subscriptions/my-wallet");
        walletReq.setServletPath("/api/v1/subscriptions/my-wallet");
        walletReq.addHeader("Authorization", "Bearer valid-token");
        assertEquals("valid-token", resolver.resolve(walletReq));

        MockHttpServletRequest changePwdReq = new MockHttpServletRequest("POST", "/api/v1/auth/change-password");
        changePwdReq.setServletPath("/api/v1/auth/change-password");
        changePwdReq.addHeader("Authorization", "Bearer valid-token");
        assertEquals("valid-token", resolver.resolve(changePwdReq));
    }
}
