package com.modules.authmodule.sso;

import com.modules.authmodule.model.SsoSession;
import com.modules.authmodule.model.User;
import com.modules.authmodule.repository.SsoSessionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Stato delle sessioni SSO: utente e sid devono corrispondere, revoca e scadenza, cache e rinnovo. */
class SsoSessionServiceTest {

    private SsoStoresTest.MutableClock clock;
    private SsoSessionRepository repository;
    private SsoSessionService service;
    private SsoSession session;

    @BeforeEach
    void setUp() {
        clock = new SsoStoresTest.MutableClock();
        repository = mock(SsoSessionRepository.class);
        service = new SsoSessionService(repository, clock);
        User user = new User();
        user.setId(42L);
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneId.systemDefault());
        session = new SsoSession(user, "sid-1", "id.token", now, now.plusHours(24));
        session.setId(5L);
        when(repository.findWithUser(5L)).thenReturn(Optional.of(session));
        when(repository.findWithUser(6L)).thenReturn(Optional.empty());
    }

    @Test
    void activeOnlyForItsUserAndSid() {
        assertThat(service.isActive(5L, 42L, "sid-1")).isTrue();
        assertThat(service.isActive(5L, 43L, "sid-1")).isFalse();
        assertThat(service.isActive(5L, 42L, "sid-2")).isFalse();
        assertThat(service.isActive(6L, 42L, "sid-1")).isFalse();
    }

    @Test
    void revokeIsImmediateOnThisInstance() {
        assertThat(service.isActive(5L, 42L, "sid-1")).isTrue();
        service.revoke(5L);
        session.setRevokedAt(LocalDateTime.ofInstant(clock.instant(), ZoneId.systemDefault()));
        assertThat(service.isActive(5L, 42L, "sid-1")).isFalse();
        verify(repository).revoke(eq(5L), any());
    }

    @Test
    void revocationFromAnotherInstanceSeenAfterCache() {
        assertThat(service.isActive(5L, 42L, "sid-1")).isTrue();
        session.setRevokedAt(LocalDateTime.ofInstant(clock.instant(), ZoneId.systemDefault()));
        assertThat(service.isActive(5L, 42L, "sid-1")).isTrue();
        clock.now = clock.now.plus(SsoSessionService.CACHE_TTL).plusSeconds(1);
        assertThat(service.isActive(5L, 42L, "sid-1")).isFalse();
    }

    @Test
    void expiredSessionIsNotActive() {
        clock.now = clock.now.plus(Duration.ofHours(25));
        assertThat(service.isActive(5L, 42L, "sid-1")).isFalse();
    }

    @Test
    void extendOnlyWhenTheRepositoryUpdatesTheRow() {
        when(repository.extend(eq(5L), any(), any())).thenReturn(1);
        when(repository.extend(eq(6L), any(), any())).thenReturn(0);
        assertThat(service.extend(5L, Instant.now().plus(Duration.ofDays(1)))).isTrue();
        assertThat(service.extend(6L, Instant.now().plus(Duration.ofDays(1)))).isFalse();
    }

    @Test
    void backchannelRevocationBySidSubOrBoth() {
        service.revokeByProvider("sid-1", "sub-1");
        verify(repository).revokeBySidAndSubject(eq("sid-1"), eq("sub-1"), any());
        service.revokeByProvider("sid-1", null);
        verify(repository).revokeBySid(eq("sid-1"), any());
        service.revokeByProvider(null, "sub-1");
        verify(repository).revokeBySubject(eq("sub-1"), any());
        assertThat(service.revokeByProvider(null, " ")).isZero();
    }
}
