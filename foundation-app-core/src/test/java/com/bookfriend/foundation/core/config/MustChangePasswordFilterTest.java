package com.bookfriend.foundation.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;




class MustChangePasswordFilterTest {

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private static void authenticate(boolean mustChange) {
        Jwt jwt = Jwt.withTokenValue("token")
                .header("alg", "HS256")
                .subject("42")
                .claim("must_change_password", mustChange)
                .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }

    private static boolean runFilter(MockHttpServletRequest request,
                                     MockHttpServletResponse response) throws Exception {
        boolean[] passed = {false};
        FilterChain chain = (req, res) -> passed[0] = true;
        new MustChangePasswordFilter().doFilter(request, response, chain);
        return passed[0];
    }

    private static MockHttpServletRequest request(String contextPath, String contextRelativePath) {
        MockHttpServletRequest request =
                new MockHttpServletRequest("POST", contextPath + contextRelativePath);
        request.setContextPath(contextPath);
        request.setServletPath(contextRelativePath);
        request.setRequestURI(contextPath + contextRelativePath);
        return request;
    }

    @Test
    void contextPathDeploymentStillAllowsPasswordChange() throws Exception {
        authenticate(true);
        MockHttpServletResponse changePassword = new MockHttpServletResponse();
        assertTrue(runFilter(request("/commerce", "/api/auth/change-password"), changePassword),
                "带 context-path 时改密接口必须放行，否则账号被 403 自锁");
        assertEquals(200, changePassword.getStatus());

        MockHttpServletResponse logout = new MockHttpServletResponse();
        assertTrue(runFilter(request("/commerce", "/api/auth/logout"), logout));
    }

    @Test
    void otherPathsRemainBlockedUnderContextPath() throws Exception {
        authenticate(true);
        MockHttpServletResponse blocked = new MockHttpServletResponse();
        assertFalse(runFilter(request("/commerce", "/api/orders"), blocked));
        assertEquals(403, blocked.getStatus());
        assertTrue(blocked.getContentAsString().contains("PASSWORD_CHANGE_REQUIRED"));



        MockHttpServletResponse nested = new MockHttpServletResponse();
        assertFalse(runFilter(request("/commerce", "/commerce/api/auth/change-password"), nested));
        assertEquals(403, nested.getStatus());
    }

    @Test
    void rootDeploymentBehaviorUnchanged() throws Exception {
        authenticate(true);
        assertTrue(runFilter(request("", "/api/auth/change-password"),
                new MockHttpServletResponse()));
        MockHttpServletResponse blocked = new MockHttpServletResponse();
        assertFalse(runFilter(request("", "/api/orders"), blocked));
        assertEquals(403, blocked.getStatus());

        authenticate(false);
        assertTrue(runFilter(request("/commerce", "/api/orders"),
                new MockHttpServletResponse()));
    }
}
