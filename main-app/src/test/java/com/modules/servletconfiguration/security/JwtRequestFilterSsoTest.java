package com.modules.servletconfiguration.security;

import com.modules.common.dto.UserDto;
import com.modules.common.finders.UserUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** I token dell'accesso con Account Axiom valgono solo con la sessione SSO attiva; quelli del login con password come prima. */
class JwtRequestFilterSsoTest {

    private JwtService jwt;
    private SsoSessionChecker sessions;
    private JwtRequestFilter filter;
    private UserDto admin;

    @BeforeEach
    void setUp() {
        jwt = SuperadminTestSupport.jwtService();
        UserUtils users = mock(UserUtils.class);
        sessions = mock(SsoSessionChecker.class);
        filter = new JwtRequestFilter();
        ReflectionTestUtils.setField(filter, "jwtService", jwt);
        ReflectionTestUtils.setField(filter, "userService", users);
        ReflectionTestUtils.setField(filter, "ssoSessions", sessions);
        admin = SuperadminTestSupport.user(42, "pizzeria", "owner@pizzeria.it", "ROLE_ADMIN", 7);
        when(users.loadUserByEmail("owner@pizzeria.it")).thenReturn(admin);
        SecurityContextHolder.clearContext();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private MockHttpServletResponse run(String token, MockFilterChain chain) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/categories/getAll");
        req.addHeader("Authorization", "Bearer " + token);
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilter(req, res, chain);
        return res;
    }

    @Test
    void activeSsoSessionAuthenticates() throws Exception {
        when(sessions.isActive(5L, 42L, "sid-1")).thenReturn(true);
        MockFilterChain chain = new MockFilterChain();
        run(jwt.generateSsoToken(admin, new JwtService.SsoClaims(5L, "sid-1")), chain);
        assertNotNull(chain.getRequest());
        assertNotNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void revokedSsoSessionIs401() throws Exception {
        when(sessions.isActive(5L, 42L, "sid-1")).thenReturn(false);
        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse res = run(jwt.generateSsoToken(admin, new JwtService.SsoClaims(5L, "sid-1")), chain);
        assertEquals(401, res.getStatus());
        assertNull(chain.getRequest(), "la richiesta non deve proseguire");
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void ssoTokenWithoutSessionServiceIs401() throws Exception {
        ReflectionTestUtils.setField(filter, "ssoSessions", null);
        MockFilterChain chain = new MockFilterChain();
        assertEquals(401, run(jwt.generateSsoToken(admin, new JwtService.SsoClaims(5L, "sid-1")), chain).getStatus());
    }

    @Test
    void passwordTokensDoNotTouchSsoSessions() throws Exception {
        MockFilterChain chain = new MockFilterChain();
        run(jwt.generateToken(admin), chain);
        assertNotNull(chain.getRequest());
        assertNotNull(SecurityContextHolder.getContext().getAuthentication());
        verifyNoInteractions(sessions);
    }

    @Test
    void ssoClaimsOnlyOnSsoTokens() {
        assertNull(jwt.extractSso(jwt.generateToken(admin)));
        assertNull(jwt.extractSso(jwt.generateImpersonationToken(admin, 1L, "boss@platform.it")));
        assertEquals(new JwtService.SsoClaims(5L, "sid-1"),
                jwt.extractSso(jwt.generateSsoToken(admin, new JwtService.SsoClaims(5L, "sid-1"))));
        assertEquals("pizzeria", jwt.extractUsername(jwt.generateSsoToken(admin, new JwtService.SsoClaims(5L, "sid-1"))));
    }
}
