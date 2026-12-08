package com.modules.authmodule.service;

import com.modules.authmodule.model.AgencyJpa;
import com.modules.authmodule.model.User;
import com.modules.authmodule.model.superadmin.AgencyAdminInfoJpa;
import com.modules.authmodule.model.superadmin.SubscriptionStatus;
import com.modules.authmodule.repository.AgencyRepository;
import com.modules.authmodule.repository.UserRepository;
import com.modules.authmodule.repository.superadmin.AgencyAdminInfoRepository;
import com.modules.authmodule.request.LoginUser;
import com.modules.authmodule.request.SsoExchangeRequest;
import com.modules.authmodule.sso.SsoCodeStore;
import com.modules.authmodule.sso.SsoConfig;
import com.modules.authmodule.sso.SsoService;
import com.modules.authmodule.sso.SsoSessionService;
import com.modules.common.config.JacksonCompatibilityConfiguration;
import com.modules.common.model.enums.Role;
import com.modules.common.utilities.Utilities;
import com.modules.mainapp.controller.SsoController;
import com.modules.mainapp.controller.UserController;
import com.modules.mainapp.security.CredentialEndpointGuard;
import com.modules.servletconfiguration.security.JwtService;
import com.modules.servletconfiguration.security.SuperadminTestSupport;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * POST /api/auth/public/sso/exchange risponde esattamente come POST /api/login per lo stesso utente: stesso status
 * HTTP, stesso JSON (con il mapper di Spring), stesse regole per email non confermata (408), cameriere non approvato
 * (406), locale bloccato (402) e superadmin. Cambia solo il token, che in più porta la sessione SSO.
 */
@SpringBootTest(classes = {JacksonAutoConfiguration.class, JacksonCompatibilityConfiguration.class})
class SsoExchangeMatchesPasswordLoginTest {

    @Autowired
    JsonMapper mapper;

    private UserRepository userRepository;
    private AgencyAdminInfoRepository infoRepository;
    private JwtService jwt;
    private SsoCodeStore codes;
    private SsoSessionService sessions;
    private UserController userController;
    private SsoController ssoController;
    private AgencyJpa agency;

    @BeforeEach
    void setUp() {
        userRepository = mock(UserRepository.class);
        PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
        when(passwordEncoder.matches(any(), any())).thenReturn(true);
        AgencyRepository agencyRepository = mock(AgencyRepository.class);
        infoRepository = mock(AgencyAdminInfoRepository.class);
        Utilities utilities = mock(Utilities.class);
        when(utilities.generateOtpEmailCode()).thenReturn("OTP-123");
        jwt = SuperadminTestSupport.jwtService();
        sessions = mock(SsoSessionService.class);
        when(sessions.extend(anyLong(), any(Instant.class))).thenReturn(true);

        AuthService authService = new AuthService(userRepository, passwordEncoder);
        ReflectionTestUtils.setField(authService, "agencyRepository", agencyRepository);
        ReflectionTestUtils.setField(authService, "agencyAdminInfoRepository", infoRepository);
        ReflectionTestUtils.setField(authService, "jwtService", jwt);
        ReflectionTestUtils.setField(authService, "utilities", utilities);
        ReflectionTestUtils.setField(authService, "ssoSessions", sessions);

        agency = new AgencyJpa("Pizzeria", "pizzeria");
        agency.setId(7L);
        agency.setTrial(true);
        agency.setBillingEndAt(OffsetDateTime.now().plusDays(10));
        when(agencyRepository.findByIdAndDeleted(7L, false)).thenReturn(Optional.of(agency));
        when(infoRepository.findById(7L)).thenReturn(Optional.empty());

        CredentialEndpointGuard guard = mock(CredentialEndpointGuard.class);
        when(guard.checkLogin(any(), any(), any())).thenReturn(new CredentialEndpointGuard.Decision(true, 200, null));
        userController = new UserController();
        ReflectionTestUtils.setField(userController, "authService", authService);
        ReflectionTestUtils.setField(userController, "credentialGuard", guard);

        codes = new SsoCodeStore();
        SsoService ssoService = new SsoService();
        ReflectionTestUtils.setField(ssoService, "config", new SsoConfig(true, "https://account.axiomgroup.it/realms/axiom",
                "digitalmenu", "s", "https://dineup.axiomgroup.it/api/auth/public/sso/callback", "https://dineup.axiomgroup.it", false));
        ReflectionTestUtils.setField(ssoService, "codeStore", codes);
        ReflectionTestUtils.setField(ssoService, "sessionService", sessions);
        ReflectionTestUtils.setField(ssoService, "userRepository", userRepository);
        ReflectionTestUtils.setField(ssoService, "authService", authService);
        ReflectionTestUtils.setField(ssoService, "jwtService", jwt);
        ssoController = new SsoController();
        ReflectionTestUtils.setField(ssoController, "ssoService", ssoService);
    }

    private User user(long id, String username, Role role, Long idAgency) {
        User u = new User(username, "Mario", "Rossi", username + "@pizzeria.it", "hash", role, idAgency, null, null, null, true);
        u.setId(id);
        u.setEmailConfirmed(true);
        when(userRepository.findByUsernameAndDeleted(username, false)).thenReturn(Optional.of(u));
        when(userRepository.findByIdAndDeleted(id, false)).thenReturn(Optional.of(u));
        return u;
    }

    private ResponseEntity<?> passwordLogin(User u) {
        return userController.login(new LoginUser(u.getUsername(), "pw"), new MockHttpServletRequest());
    }

    private ResponseEntity<?> ssoExchange(User u) {
        SsoExchangeRequest body = new SsoExchangeRequest();
        body.setCode(codes.issue(new SsoCodeStore.Grant(u.getId(), 5L, "sid-1")));
        ResponseEntity<?> r = ssoController.exchange(body);
        assertEquals("no-store", r.getHeaders().getCacheControl());
        return r;
    }

    private ObjectNode json(ResponseEntity<?> r) {
        return (ObjectNode) mapper.valueToTree(r.getBody());
    }

    /** Stesso status HTTP e stesso JSON, token escluso; il token SSO ha gli stessi claim più la sessione. */
    private void assertSameLogin(User u) {
        ResponseEntity<?> password = passwordLogin(u);
        ResponseEntity<?> sso = ssoExchange(u);
        assertEquals(password.getStatusCode(), sso.getStatusCode());
        ObjectNode p = json(password);
        ObjectNode s = json(sso);
        assertEquals(p.propertyNames().stream().toList(), s.propertyNames().stream().toList(), "stesse proprietà, stesso ordine");
        String passwordToken = p.remove("accessToken").asString();
        String ssoToken = s.remove("accessToken").asString();
        assertEquals(p, s);
        assertEquals(200, s.get("status").asInt());

        Claims pc = jwt.extractAll(passwordToken);
        Claims sc = jwt.extractAll(ssoToken);
        assertEquals(pc.getSubject(), sc.getSubject());
        assertEquals(pc.get("email"), sc.get("email"));
        assertEquals(pc.get("id"), sc.get("id"));
        assertNull(JwtService.ssoClaims(pc));
        assertEquals(new JwtService.SsoClaims(5L, "sid-1"), JwtService.ssoClaims(sc));
        verify(sessions).extend(eq(5L), any(Instant.class));
    }

    @Test
    void ownerGetsTheSameResponse() {
        assertSameLogin(user(42, "pizzeria", Role.ROLE_ADMIN, 7L));
    }

    @Test
    void approvedWaiterGetsTheSameResponse() {
        User waiter = user(43, "pizzeria1", Role.ROLE_WAITER, 7L);
        waiter.setGeneralConfirmed(true);
        assertSameLogin(waiter);
    }

    @Test
    void superadminGetsTheSameResponse() {
        assertSameLogin(user(1, "boss", Role.ROLE_SUPERADMIN, null));
    }

    @Test
    void waiterNotApprovedIs406LikePasswordLogin() {
        User waiter = user(44, "pizzeria2", Role.ROLE_WAITER, 7L);
        waiter.setGeneralConfirmed(false);
        ResponseEntity<?> password = passwordLogin(waiter);
        ResponseEntity<?> sso = ssoExchange(waiter);
        assertEquals(password.getStatusCode(), sso.getStatusCode());
        assertEquals(json(password), json(sso));
        assertEquals(406, json(sso).get("status").asInt());
        verify(sessions).revoke(5L);
    }

    @Test
    void unconfirmedEmailIs408LikePasswordLogin() {
        User u = user(45, "pizzeria3", Role.ROLE_ADMIN, 7L);
        u.setEmailConfirmed(false);
        JsonNode password = json(passwordLogin(u));
        JsonNode sso = json(ssoExchange(u));
        assertEquals(password, sso);
        assertEquals(408, sso.get("status").asInt());
        verify(sessions).revoke(5L);
    }

    @Test
    void blockedVenueIs402LikePasswordLogin() {
        User u = user(46, "pizzeria4", Role.ROLE_ADMIN, 7L);
        AgencyAdminInfoJpa info = new AgencyAdminInfoJpa(7L);
        info.setSubscriptionStatus(SubscriptionStatus.SUSPENDED);
        when(infoRepository.findById(7L)).thenReturn(Optional.of(info));
        ResponseEntity<?> password = passwordLogin(u);
        ResponseEntity<?> sso = ssoExchange(u);
        assertEquals(password.getStatusCode(), sso.getStatusCode());
        assertEquals(json(password), json(sso));
        assertEquals(402, json(sso).get("status").asInt());
    }

    @Test
    void invalidCodeIs400() {
        SsoExchangeRequest body = new SsoExchangeRequest();
        body.setCode("non-valido");
        ResponseEntity<?> r = ssoController.exchange(body);
        assertEquals(400, r.getStatusCode().value());
        assertInstanceOf(String.class, r.getBody());
        assertEquals(400, ssoController.exchange(null).getStatusCode().value());
    }
}
