package com.modules.mainapp.entitlement;

import com.modules.authmodule.model.AgencyJpa;
import com.modules.authmodule.model.User;
import com.modules.authmodule.model.subscription.AppModule;
import com.modules.authmodule.model.superadmin.AgencyAdminInfoJpa;
import com.modules.authmodule.model.superadmin.SubscriptionStatus;
import com.modules.authmodule.repository.AgencyRepository;
import com.modules.authmodule.repository.UserRepository;
import com.modules.authmodule.repository.superadmin.AgencyAdminInfoRepository;
import com.modules.common.dto.UserDto;
import com.modules.common.exceptions.GlobalExceptionHandler;
import com.modules.mainapp.controller.EntitlementController;
import com.modules.mainapp.controller.PublicTableSessionController;
import com.modules.ordermodule.service.TableSessionService;
import com.modules.servletconfiguration.model.CustomUserDetails;
import com.modules.servletconfiguration.security.AuthenticatedUserProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Locale sospeso: niente ordini né pagamenti, tranne per l'accesso di supporto di Axiom. */
class EntitlementServiceTest {

    private final AgencyRepository agencies = mock(AgencyRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final AuthenticatedUserProvider auth = mock(AuthenticatedUserProvider.class);
    private final AgencyAdminInfoJpa info = new AgencyAdminInfoJpa(7L);
    private final EntitlementService service = new EntitlementService();
    private AgencyJpa agency;

    @BeforeEach
    void setUp() {
        agency = new AgencyJpa("Da Mario", "damario");
        agency.setId(7L);
        agency.setPlanCode("COMPLETO");
        agency.setTrial(false);
        AgencyAdminInfoRepository infos = mock(AgencyAdminInfoRepository.class);
        when(infos.findById(7L)).thenReturn(Optional.of(info));
        when(agencies.findByIdAndDeleted(7L, false)).thenReturn(Optional.of(agency));
        when(agencies.findByNameAndDeleted("damario", false)).thenReturn(Optional.of(agency));
        when(auth.getAgencyId()).thenReturn(7L);
        ReflectionTestUtils.setField(service, "agencyRepository", agencies);
        ReflectionTestUtils.setField(service, "userRepository", users);
        ReflectionTestUtils.setField(service, "adminInfoRepository", infos);
        ReflectionTestUtils.setField(service, "authUserProvider", auth);
        info.setSubscriptionStatus(SubscriptionStatus.SUSPENDED);
    }

    private void loggedIn(boolean support) {
        UserDto owner = new UserDto(42L, "damario", "a@example.com", "ROLE_ADMIN", "", 7L, true, true, "", "", "", "A", "B");
        when(auth.getCurrentDetails()).thenReturn(support ? new CustomUserDetails(owner, 1L, "boss@example.com") : new CustomUserDetails(owner));
    }

    @Test
    void sospeso_nessunModuloPerClientiEPersonale_tuttoPerIlSupporto() {
        assertTrue(service.isBlocked(7L));
        assertTrue(service.forLocalname("damario").orElseThrow().modules().isEmpty());
        assertFalse(service.agencyHas(7L, AppModule.ONLINE));
        loggedIn(false);
        assertTrue(service.current().modules().isEmpty());
        loggedIn(true);
        assertTrue(service.current().has(AppModule.SALA));

        info.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
        assertTrue(service.forLocalname("damario").orElseThrow().has(AppModule.ONLINE));
    }

    /** Gli endpoint pubblici accettano anche lo username di un cameriere: non deve essere un modo per ordinare lo stesso. */
    @Test
    void nomeDiUnUtenteDelLocale_valeComeIlLocale() {
        User waiter = new User();
        waiter.setIdAgency(7L);
        when(users.findByUsernameAndDeleted("damario1", false)).thenReturn(Optional.of(waiter));
        assertTrue(service.forLocalname("damario1").orElseThrow().modules().isEmpty());
        assertTrue(service.forLocalname("nessuno").isEmpty());
    }

    @Test
    void sessioneAlTavoloGiaAperta_nonSiPuoPiuOrdinare() {
        TableSessionService sessions = mock(TableSessionService.class);
        when(sessions.agencyOf("s1")).thenReturn(7L);
        PublicTableSessionController controller = new PublicTableSessionController();
        ReflectionTestUtils.setField(controller, "tableSessionService", sessions);
        ReflectionTestUtils.setField(controller, "entitlementService", service);
        PublicTableSessionController.ReadyReq ready = new PublicTableSessionController.ReadyReq();
        ready.setClientSessionId("c1");
        PublicTableSessionController.NotReadyReq submit = new PublicTableSessionController.NotReadyReq();
        submit.setClientSessionId("c1");

        assertThrows(ModuleNotActiveException.class, () -> controller.ready("s1", ready));
        assertThrows(ModuleNotActiveException.class, () -> controller.submit("s1", submit));
        verify(sessions, never()).setReady(any(), any(), any());
        verify(sessions, never()).submit(any(), any());

        info.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
        when(sessions.submit("s1", "c1")).thenReturn(new java.util.HashMap<>(Map.of("ok", true)));
        assertEquals(200, controller.submit("s1", submit).getStatusCode().value());
    }

    /** Il locale nel corpo o nella sessione lo controlla il controller: la risposta deve essere 403, non un 500 generico. */
    @Test
    void rifiutoDelController_403ConIlMotivo() throws Exception {
        try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
            ctx.setServletContext(new MockServletContext());
            // il gestore generico è registrato per primo, come può capitare nel programma vero
            ctx.register(GlobalExceptionHandler.class, ModuleAccessAdvice.class, RefusingController.class, Mvc.class);
            ctx.refresh();
            MockHttpServletResponse r = MockMvcBuilders.webAppContextSetup(ctx).build()
                    .perform(MockMvcRequestBuilders.post("/ordine")).andReturn().getResponse();
            assertEquals(403, r.getStatus());
            assertTrue(r.getContentAsString().contains("MODULE_NOT_ACTIVE"), r.getContentAsString());
        }
    }

    @EnableWebMvc
    static class Mvc {
    }

    @RestController
    static class RefusingController {
        @PostMapping("/ordine")
        public void order() {
            throw new ModuleNotActiveException(AppModule.SALA);
        }
    }

    @Test
    void rispostaDeiPermessi_diceSeIlBaseVaPagato() {
        info.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
        EntitlementController controller = new EntitlementController();
        ReflectionTestUtils.setField(controller, "entitlementService", service);
        ReflectionTestUtils.setField(controller, "agencyRepository", agencies);
        ReflectionTestUtils.setField(controller, "authUserProvider", auth);
        OffsetDateTime past = OffsetDateTime.parse("2026-01-31T23:59:59+01:00");
        agency.setBaseFreeUntil(past);

        Map<String, Object> paying = controller.mine().getBody();
        assertNull(paying.get("baseFreeUntil"));
        assertTrue(paying.containsKey("baseFreeUntil"));
        assertEquals(false, paying.get("baseDue"));

        agency.setPlanCode("FREE");
        Map<String, Object> due = controller.mine().getBody();
        assertEquals(past.toString(), due.get("baseFreeUntil"));
        assertEquals(true, due.get("baseDue"));
        assertEquals(List.of("plan", "modules", "trial", "endsAt", "baseFreeUntil", "baseDue"), List.copyOf(due.keySet()));
    }
}
