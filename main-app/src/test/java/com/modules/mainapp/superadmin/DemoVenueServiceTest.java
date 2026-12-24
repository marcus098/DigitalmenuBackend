package com.modules.mainapp.superadmin;

import com.modules.authmodule.model.AgencyJpa;
import com.modules.authmodule.model.User;
import com.modules.authmodule.model.superadmin.AgencyAdminInfoJpa;
import com.modules.authmodule.model.superadmin.SubscriptionStatus;
import com.modules.authmodule.model.superadmin.SuperadminAction;
import com.modules.authmodule.repository.AgencyRepository;
import com.modules.authmodule.repository.UserRepository;
import com.modules.authmodule.repository.superadmin.AgencyAdminInfoRepository;
import com.modules.authmodule.service.SubscriptionRules;
import com.modules.common.dto.StyleDto;
import com.modules.common.finders.StyleUtils;
import com.modules.common.model.enums.Role;
import com.modules.common.utilities.Utilities;
import com.modules.mainapp.siteaccess.SiteAccessService;
import com.modules.mainapp.superadmin.SuperadminDtos.DemoVenueCreate;
import com.modules.mainapp.superadmin.SuperadminDtos.DemoVenueCreated;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DemoVenueServiceTest {

    private static final String EMAIL = "demo+osteria-prova@piattaforma.it";

    private AgencyRepository agencies;
    private UserRepository users;
    private AgencyAdminInfoRepository infos;
    private SuperadminAuditService audit;
    private SiteAccessService siteAccess;
    private StyleUtils styles;
    private PasswordEncoder encoder;
    private DemoVenueService service;
    private final SuperadminService.Actor actor = new SuperadminService.Actor(1L, "boss@piattaforma.it", "10.0.0.1");

    @BeforeEach
    void setUp() {
        agencies = mock(AgencyRepository.class);
        users = mock(UserRepository.class);
        infos = mock(AgencyAdminInfoRepository.class);
        audit = mock(SuperadminAuditService.class);
        siteAccess = mock(SiteAccessService.class);
        styles = mock(StyleUtils.class);
        encoder = mock(PasswordEncoder.class);
        Utilities utilities = mock(Utilities.class);
        when(utilities.generateOtpEmailCode()).thenReturn("otp1", "otp2", "otp3", "otp4");
        when(encoder.encode(anyString())).thenReturn("hash");
        when(agencies.save(any())).thenAnswer(i -> {
            AgencyJpa a = i.getArgument(0);
            if (a.getId() == null) a.setId(7L);
            return a;
        });
        when(users.save(any())).thenAnswer(i -> {
            User u = i.getArgument(0);
            if (u.getId() == null) u.setId(42L);
            return u;
        });
        service = new DemoVenueService(agencies, users, infos, audit, siteAccess, styles, utilities, encoder);
    }

    private static DemoVenueCreate body(String localname) {
        return new DemoVenueCreate(localname, "Osteria Prova", EMAIL, "prova-4821", 60);
    }

    private static int status(Runnable r) {
        return assertThrows(ResponseStatusException.class, r::run).getStatusCode().value();
    }

    @Test
    void createsAProtectedVenueInTrialWithATechnicalOwner() {
        DemoVenueCreated created = service.create(body("osteria-prova"), actor);
        assertEquals(7L, created.id());
        assertEquals("osteria-prova", created.localname());

        ArgumentCaptor<AgencyJpa> agency = ArgumentCaptor.forClass(AgencyJpa.class);
        verify(agencies).save(agency.capture());
        assertEquals("osteria-prova", agency.getValue().getName());
        assertEquals("Osteria Prova", agency.getValue().getOriginalName());
        // in prova: tutti i moduli attivi adesso, pacchetto base alla scadenza
        OffsetDateTime now = OffsetDateTime.now();
        assertEquals(4, SubscriptionRules.entitlements(agency.getValue(), now).modules().size());
        assertTrue(SubscriptionRules.entitlements(agency.getValue(), now.plusDays(61)).modules().isEmpty());

        ArgumentCaptor<User> owner = ArgumentCaptor.forClass(User.class);
        verify(users).save(owner.capture());
        assertEquals(EMAIL, owner.getValue().getEmail());
        assertEquals("ROLE_ADMIN", owner.getValue().getRole());
        assertEquals("hash", owner.getValue().getPassword());
        ArgumentCaptor<String> random = ArgumentCaptor.forClass(String.class);
        verify(encoder).encode(random.capture());
        assertTrue(random.getValue().length() >= 40);

        ArgumentCaptor<StyleDto> style = ArgumentCaptor.forClass(StyleDto.class);
        verify(styles).saveNewStyle(style.capture(), eq(7L), eq(42L));
        assertEquals("Osteria Prova", style.getValue().getRestaurantName());

        ArgumentCaptor<AgencyAdminInfoJpa> info = ArgumentCaptor.forClass(AgencyAdminInfoJpa.class);
        verify(infos).save(info.capture());
        assertEquals("DEMO", info.getValue().getPlan());
        assertEquals(SubscriptionStatus.TRIAL, info.getValue().getSubscriptionStatus());

        InOrder order = inOrder(agencies, siteAccess);
        order.verify(agencies).save(any());
        order.verify(siteAccess).setPassword(7L, "prova-4821");
        // la password del sito non finisce nel registro
        verify(audit).record(eq(1L), anyString(), eq(7L), eq(SuperadminAction.SUBSCRIPTION_UPDATE),
                argThat(d -> d.contains("osteria-prova") && !d.contains("4821")), anyString());
    }

    @Test
    void rejectsInvalidData() {
        assertEquals(400, status(() -> service.create(null, actor)));
        for (String bad : new String[]{null, "", "ab", "Osteria", "osteria prova", "-osteria", "osteria-", "a/b", "x".repeat(40)}) {
            assertEquals(400, status(() -> service.create(body(bad), actor)), "localname: " + bad);
        }
        assertEquals(400, status(() -> service.create(body("menu-digitale"), actor)));
        assertEquals(400, status(() -> service.create(new DemoVenueCreate("osteria-prova", " ", EMAIL, "prova-4821", 60), actor)));
        assertEquals(400, status(() -> service.create(new DemoVenueCreate("osteria-prova", "Osteria", "non-email", "prova-4821", 60), actor)));
        assertEquals(400, status(() -> service.create(new DemoVenueCreate("osteria-prova", "Osteria", EMAIL, " ", 60), actor)));
        assertEquals(400, status(() -> service.create(new DemoVenueCreate("osteria-prova", "Osteria", EMAIL, "prova-4821", 0), actor)));
        verify(agencies, never()).save(any());
        verify(users, never()).save(any());
    }

    @Test
    void rejectsDuplicates() {
        when(agencies.existsByNameAndDeleted("preso", false)).thenReturn(true);
        assertEquals(409, status(() -> service.create(body("preso"), actor)));

        when(agencies.findByHostLabel("quasi-preso")).thenReturn(List.of(new AgencyJpa("Quasi", "Quasi_Preso")));
        assertEquals(409, status(() -> service.create(body("quasi-preso"), actor)));

        when(users.findAllByEmailIgnoreCase(EMAIL)).thenReturn(List.of(new User()));
        assertEquals(409, status(() -> service.create(body("osteria-prova"), actor)));
        verify(agencies, never()).save(any());
    }

    @Test
    void deletesOnlyDemoVenues() {
        AgencyJpa agency = new AgencyJpa("Osteria Prova", "osteria-prova");
        agency.setId(7L);
        when(agencies.findByIdAndDeleted(7L, false)).thenReturn(Optional.of(agency));
        User owner = new User("osteria-prova", "Osteria Prova", "(demo)", EMAIL, "hash", Role.ROLE_ADMIN, 7L, "", null, null, true);
        owner.setId(42L);
        when(users.findAllByIdAgencyOrderByCreatedAtAscIdAsc(7L)).thenReturn(List.of(owner));
        AgencyAdminInfoJpa info = new AgencyAdminInfoJpa(7L);
        info.setPlan("Cliente");
        when(infos.findById(7L)).thenReturn(Optional.of(info));

        assertEquals(404, status(() -> service.delete(99L, actor)));
        assertEquals(409, status(() -> service.delete(7L, actor)));
        assertFalse(agency.isDeleted());

        info.setPlan("DEMO");
        service.delete(7L, actor);
        assertTrue(agency.isDeleted());
        assertTrue(owner.isDeleted());
        // email e username tornano liberi per un nuovo locale
        assertNotEquals(EMAIL, owner.getEmail());
        assertNotEquals("osteria-prova", owner.getUsername());
    }

    @Test
    void activationHandsTheVenueToTheRealOwner() {
        AgencyJpa agency = new AgencyJpa("Osteria Prova", "osteria-prova");
        agency.setId(7L);
        when(agencies.findByIdAndDeleted(7L, false)).thenReturn(Optional.of(agency));
        User owner = new User("osteria-prova", "Osteria Prova", "(demo)", EMAIL, "vecchio", Role.ROLE_ADMIN, 7L, "", null, null, true);
        owner.setId(42L);
        when(users.findFirstByIdAgencyAndRoleAndDeletedOrderByCreatedAtAscIdAsc(7L, "ROLE_ADMIN", false)).thenReturn(Optional.of(owner));
        AgencyAdminInfoJpa info = new AgencyAdminInfoJpa(7L);
        info.setPlan("DEMO");
        when(infos.findById(7L)).thenReturn(Optional.of(info));
        SuperadminDtos.DemoVenueActivate body = new SuperadminDtos.DemoVenueActivate(" anna@osteria.it ", "Anna", "Bianchi", "045 123");

        assertEquals(400, status(() -> service.activate(7L, null, actor)));
        assertEquals(400, status(() -> service.activate(7L, new SuperadminDtos.DemoVenueActivate("no", "Anna", null, null), actor)));
        assertEquals(400, status(() -> service.activate(7L, new SuperadminDtos.DemoVenueActivate("anna@osteria.it", " ", null, null), actor)));
        assertEquals(404, status(() -> service.activate(99L, body, actor)));
        User other = new User();
        other.setId(50L);
        when(users.findAllByEmailIgnoreCase("anna@osteria.it")).thenReturn(List.of(other));
        assertEquals(409, status(() -> service.activate(7L, body, actor)));
        when(users.findAllByEmailIgnoreCase("anna@osteria.it")).thenReturn(List.of());
        assertEquals(EMAIL, owner.getEmail());

        SuperadminDtos.DemoVenueActivated done = service.activate(7L, body, actor);
        assertEquals("anna@osteria.it", done.email());
        assertEquals("anna@osteria.it", owner.getEmail());
        assertEquals("Anna", owner.getName());
        assertEquals("hash", owner.getPassword());
        assertEquals(12, done.password().length());
        verify(encoder).encode(done.password());
        assertEquals(SubscriptionStatus.ACTIVE, info.getSubscriptionStatus());
        assertNotNull(info.getActiveFrom());
        // i 6 mesi di Base gratuito partono dal passaggio, non dalla creazione della demo
        assertNotNull(agency.getBaseFreeUntil());
        assertTrue(java.time.Duration.between(java.time.OffsetDateTime.now().plusMonths(6), agency.getBaseFreeUntil()).abs().toDays() < 2);
        verify(agencies).save(agency);
        // la password provvisoria non finisce né nel registro né in un eventuale log dell'oggetto
        verify(audit).record(anyLong(), anyString(), eq(7L), any(), argThat(d -> !d.contains(done.password())), anyString());
        assertFalse(done.toString().contains(done.password()));

        // non è più una demo: né seconda attivazione né eliminazione
        assertEquals(409, status(() -> service.activate(7L, body, actor)));
        assertEquals(409, status(() -> service.delete(7L, actor)));
    }
}
