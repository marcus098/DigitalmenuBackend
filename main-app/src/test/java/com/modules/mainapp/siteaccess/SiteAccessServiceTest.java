package com.modules.mainapp.siteaccess;

import com.modules.authmodule.model.AgencyJpa;
import com.modules.authmodule.repository.AgencyRepository;
import com.modules.common.dto.UserDto;
import com.modules.common.siteaccess.SiteAccessToken;
import com.modules.mainapp.config.IpRateLimiter;
import com.modules.servletconfiguration.model.CustomUserDetails;
import com.modules.servletconfiguration.security.AuthenticatedUserProvider;
import com.modules.tablemodule.repository.TableEntityRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SiteAccessServiceTest {

    private static final String SECRET = "segreto-di-prova-per-i-test";

    private AgencyRepository agencyRepository;
    private AuthenticatedUserProvider authUserProvider;
    private SiteAccessService service;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
    private AgencyJpa demo;

    @BeforeEach
    void setUp() {
        agencyRepository = mock(AgencyRepository.class);
        authUserProvider = mock(AuthenticatedUserProvider.class);
        service = new SiteAccessService(agencyRepository, mock(TableEntityRepository.class), encoder,
                authUserProvider, new IpRateLimiter(), SECRET);
        demo = new AgencyJpa("Bar Demo", "bardemo");
        demo.setId(7L);
        demo.setSitePasswordHash(encoder.encode("aperitivo"));
        when(agencyRepository.findByNameAndDeleted("bardemo", false)).thenReturn(Optional.of(demo));
        when(agencyRepository.findByIdAndDeleted(7L, false)).thenReturn(Optional.of(demo));
    }

    @Test
    void anteprimaSenzaPasswordPerTitolareCamerieriESuperadmin_nonPerIRider() throws Exception {
        String rule = SiteAccessController.class.getMethod("preview", String.class).getAnnotation(PreAuthorize.class).value();
        assertEquals("hasAnyRole('ROLE_ADMIN','ROLE_WAITER','ROLE_SUPERADMIN')", rule);
    }

    @Test
    void sitoPubblicoSempreVisibile() {
        demo.setSitePasswordHash(null);
        assertDoesNotThrow(() -> service.assertSiteAccess(demo, new MockHttpServletRequest()));
    }

    @Test
    void sitoProtettoSenzaTokenEBloccato() {
        assertThrows(SiteLockedException.class, () -> service.assertSiteAccess(demo, new MockHttpServletRequest()));
        assertThrows(SiteLockedException.class, () -> service.assertForLocalname("bardemo", new MockHttpServletRequest()));
    }

    @Test
    void passwordGiustaDaUnTokenCheSblocca() {
        SiteAccessService.UnlockResult r = service.unlock("bardemo", "aperitivo", "1.2.3.4").orElseThrow();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(SiteAccessToken.HEADER, r.token());
        assertDoesNotThrow(() -> service.assertSiteAccess(demo, request));
        assertTrue(r.expiresAt().isAfter(Instant.now().plusSeconds(11 * 3600)));
    }

    @Test
    void tokenDiUnAltroLocaleNonSblocca() {
        String other = new SiteAccessToken(SECRET).issue(8, Instant.now().plusSeconds(3600));
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(SiteAccessToken.HEADER, other);
        assertThrows(SiteLockedException.class, () -> service.assertSiteAccess(demo, request));
    }

    @Test
    void passwordSbagliataNessunToken() {
        assertTrue(service.unlock("bardemo", "sbagliata", "1.2.3.4").isEmpty());
        assertTrue(service.unlock("bardemo", null, "1.2.3.4").isEmpty());
    }

    @Test
    void troppiTentativi429() {
        for (int i = 0; i < SiteAccessService.MAX_ATTEMPTS; i++) {
            service.unlock("bardemo", "sbagliata", "5.6.7.8");
        }
        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> service.unlock("bardemo", "aperitivo", "5.6.7.8"));
        assertEquals(429, e.getStatusCode().value());
        // altro IP: non bloccato
        assertTrue(service.unlock("bardemo", "aperitivo", "9.9.9.9").isPresent());
    }

    @Test
    void staffDelLocaleESuperadminPassano() {
        UserDto waiter = user("ROLE_WAITER", 7L);
        when(authUserProvider.getCurrentDetails()).thenReturn(new CustomUserDetails(waiter));
        when(authUserProvider.getAuthenticatedUser()).thenReturn(waiter);
        assertDoesNotThrow(() -> service.assertSiteAccess(demo, new MockHttpServletRequest()));

        UserDto otherVenue = user("ROLE_ADMIN", 8L);
        when(authUserProvider.getCurrentDetails()).thenReturn(new CustomUserDetails(otherVenue));
        when(authUserProvider.getAuthenticatedUser()).thenReturn(otherVenue);
        assertThrows(SiteLockedException.class, () -> service.assertSiteAccess(demo, new MockHttpServletRequest()));

        UserDto superadmin = user("ROLE_SUPERADMIN", 0L);
        when(authUserProvider.getCurrentDetails()).thenReturn(new CustomUserDetails(superadmin));
        assertDoesNotThrow(() -> service.assertSiteAccess(demo, new MockHttpServletRequest()));
    }

    @Test
    void impostaERimuoviPassword() {
        demo.setSitePasswordHash(null);
        assertThrows(ResponseStatusException.class, () -> service.setPassword(7L, "ab"));
        service.setPassword(7L, "spritz2026");
        assertNotNull(demo.getSitePasswordHash());
        assertNotEquals("spritz2026", demo.getSitePasswordHash());
        assertTrue(service.isProtected(7L));
        service.clearPassword(7L);
        assertNull(demo.getSitePasswordHash());
        assertFalse(service.isProtected(7L));
    }

    @Test
    void endpointControllatiDallInterceptor() {
        assertTrue(SiteAccessInterceptor.isGated("/api/public/menu-translations/bardemo"));
        assertTrue(SiteAccessInterceptor.isGated("/api/public/entitlements/bardemo"));
        assertTrue(SiteAccessInterceptor.isGated("/api/public/orders/takeaway/bardemo"));
        assertFalse(SiteAccessInterceptor.isGated("/api/public/site-access/bardemo"));
        assertFalse(SiteAccessInterceptor.isGated("/api/public/venue-host/bar-demo"));
        assertFalse(SiteAccessInterceptor.isGated("/api/products/add"));
    }

    private static UserDto user(String role, long idAgency) {
        UserDto u = new UserDto();
        u.setId(1L);
        u.setUsername("utente");
        u.setEmail("utente@example.com");
        u.setRole(role);
        u.setIdAgency(idAgency);
        return u;
    }
}
