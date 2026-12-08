package com.modules.authmodule.service;

import com.axiomgroup.auth.config.AxiomAuthProperties;
import com.axiomgroup.auth.jwt.AxiomJwtService;
import com.modules.authmodule.model.AgencyJpa;
import com.modules.authmodule.model.User;
import com.modules.authmodule.repository.AgencyRepository;
import com.modules.authmodule.repository.UserRepository;
import com.modules.authmodule.repository.superadmin.AgencyAdminInfoRepository;
import com.modules.common.model.enums.Role;
import com.modules.common.responses.AuthResponse;
import com.modules.servletconfiguration.security.AuthenticatedUserProvider;
import com.modules.servletconfiguration.security.JwtService;
import com.modules.servletconfiguration.security.SsoSessionChecker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Rinnovo da /api/user/check: un token SSO resta legato alla sua sessione, che si allunga (se ancora attiva). */
class AuthServiceSsoRenewalTest {

    private JwtService jwt;
    private SsoSessionChecker sessions;
    private AuthService service;
    private User admin;

    @BeforeEach
    void setUp() {
        byte[] k = new byte[64];
        new SecureRandom().nextBytes(k);
        AxiomAuthProperties.Jwt props = new AxiomAuthProperties.Jwt();
        props.setSecretKey(Base64.getEncoder().encodeToString(k));
        props.setForceHs256(true);
        props.setEmitRolesClaim(false);
        props.setEmitRoleClaim(false);
        props.setEmitTokenVersionClaim(false);
        // Durata 1 ora, soglia di rinnovo 2 ore: ogni token è "in scadenza"
        jwt = new JwtService(new AxiomJwtService(props), 3_600_000L, 7_200_000L);

        UserRepository userRepository = mock(UserRepository.class);
        AgencyRepository agencyRepository = mock(AgencyRepository.class);
        AgencyAdminInfoRepository infoRepository = mock(AgencyAdminInfoRepository.class);
        UserService userService = mock(UserService.class);
        AuthenticatedUserProvider authUserProvider = mock(AuthenticatedUserProvider.class);
        sessions = mock(SsoSessionChecker.class);
        service = new AuthService(userRepository, mock(PasswordEncoder.class));
        ReflectionTestUtils.setField(service, "agencyRepository", agencyRepository);
        ReflectionTestUtils.setField(service, "agencyAdminInfoRepository", infoRepository);
        ReflectionTestUtils.setField(service, "userService", userService);
        ReflectionTestUtils.setField(service, "authUserProvider", authUserProvider);
        ReflectionTestUtils.setField(service, "jwtService", jwt);
        ReflectionTestUtils.setField(service, "ssoSessions", sessions);

        AgencyJpa agency = new AgencyJpa("Pizzeria", "pizzeria");
        agency.setId(7L);
        agency.setBillingEndAt(OffsetDateTime.now().plusDays(30));
        when(agencyRepository.findByIdAndDeleted(7L, false)).thenReturn(Optional.of(agency));
        when(infoRepository.findById(7L)).thenReturn(Optional.empty());
        admin = new User("pizzeria", "Mario", "Rossi", "owner@pizzeria.it", "hash", Role.ROLE_ADMIN, 7L, null, null, null, true);
        admin.setId(42L);
        admin.setEmailConfirmed(true);
        when(authUserProvider.getUserId()).thenReturn(42L);
        when(userService.loadUserById(42L)).thenReturn(admin);
    }

    @Test
    void renewedSsoTokenKeepsTheSessionAndExtendsIt() {
        when(sessions.extend(eq(5L), any(Instant.class))).thenReturn(true);
        String token = jwt.generateSsoToken(AuthService.toDto(admin), new JwtService.SsoClaims(5L, "sid-1"));

        AuthResponse r = service.checkToken(token);

        assertEquals(200, r.getStatus());
        assertTrue(r.isNew());
        assertEquals(new JwtService.SsoClaims(5L, "sid-1"), jwt.extractSso(r.getAccessToken()));
        verify(sessions).extend(5L, jwt.extractExpiration(r.getAccessToken()).toInstant());
    }

    @Test
    void endedSsoSessionIsNotRenewed() {
        when(sessions.extend(eq(5L), any(Instant.class))).thenReturn(false);
        AuthResponse r = service.checkToken(jwt.generateSsoToken(AuthService.toDto(admin), new JwtService.SsoClaims(5L, "sid-1")));
        assertEquals(200, r.getStatus());
        assertFalse(r.isNew());
        assertEquals("", r.getAccessToken());
    }

    @Test
    void passwordTokenRenewalUnchanged() {
        AuthResponse r = service.checkToken(jwt.generateToken(AuthService.toDto(admin)));
        assertTrue(r.isNew());
        assertNull(jwt.extractSso(r.getAccessToken()));
        verifyNoInteractions(sessions);
    }
}
