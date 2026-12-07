package com.modules.authmodule;

import com.modules.authmodule.model.AgencyJpa;
import com.modules.authmodule.model.subscription.AppModule;
import com.modules.authmodule.model.subscription.Entitlements;
import com.modules.authmodule.model.subscription.PlanCode;
import com.modules.authmodule.model.superadmin.AgencyAdminInfoJpa;
import com.modules.authmodule.model.superadmin.SubscriptionStatus;
import com.modules.authmodule.service.SubscriptionRules;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.EnumSet;

import static org.junit.jupiter.api.Assertions.*;

class SubscriptionRulesEntitlementsTest {

    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-05T12:00:00+01:00");

    private static AgencyJpa agency(String plan, boolean trial, OffsetDateTime trialEnd, OffsetDateTime billingEnd) {
        AgencyJpa a = new AgencyJpa("Da Mario", "damario");
        a.setPlanCode(plan);
        a.setTrial(trial);
        a.setTrialEndAt(trialEnd);
        a.setBillingEndAt(billingEnd);
        return a;
    }

    @Test
    void localeSenzaPacchettoRestaConTuttoAttivo() {
        Entitlements e = SubscriptionRules.entitlements(agency(null, true, NOW.minusDays(200), NOW.minusDays(200)), NOW);
        assertEquals(PlanCode.COMPLETO, e.plan());
        assertEquals(EnumSet.allOf(AppModule.class), e.modules());
        assertFalse(e.trial());
    }

    @Test
    void localeSenzaPacchettoScadutoScendeAlGratuitoInveceDiBloccarsi() {
        AgencyJpa a = agency(null, false, null, NOW.minusDays(1));
        assertEquals(PlanCode.FREE, SubscriptionRules.entitlements(a, NOW).plan());
        assertFalse(SubscriptionRules.isBlocked(a, null, NOW));
    }

    @Test
    void provaInCorsoDaTuttiIModuli() {
        Entitlements e = SubscriptionRules.entitlements(agency("FREE", true, NOW.plusDays(10), NOW.plusDays(10)), NOW);
        assertTrue(e.trial());
        assertEquals(EnumSet.allOf(AppModule.class), e.modules());
        assertEquals(NOW.plusDays(10), e.endsAt());
    }

    @Test
    void provaFinitaTornaAlGratuito() {
        Entitlements e = SubscriptionRules.entitlements(agency("FREE", true, NOW.minusDays(1), NOW.minusDays(1)), NOW);
        assertEquals(PlanCode.FREE, e.plan());
        assertTrue(e.modules().isEmpty());
        assertFalse(e.trial());
    }

    @Test
    void pacchettoSalaHaSoloLaSala() {
        Entitlements e = SubscriptionRules.entitlements(agency("SALA", false, null, NOW.plusDays(30)), NOW);
        assertEquals(EnumSet.of(AppModule.SALA), e.modules());
        assertTrue(e.hasAny(AppModule.SALA, AppModule.ONLINE));
        assertFalse(e.has(AppModule.ONLINE));
    }

    @Test
    void pacchettoAPagamentoScadutoScendeAlGratuito() {
        Entitlements e = SubscriptionRules.entitlements(agency("COMPLETO", false, null, NOW.minusHours(1)), NOW);
        assertEquals(PlanCode.FREE, e.plan());
        assertTrue(e.modules().isEmpty());
    }

    @Test
    void pacchettoSenzaScadenzaNonScade() {
        Entitlements e = SubscriptionRules.entitlements(agency("COMPLETO", false, null, null), NOW);
        assertEquals(EnumSet.allOf(AppModule.class), e.modules());
    }

    @Test
    void pacchettoCustomUsaIModuliScelti() {
        AgencyJpa a = agency("CUSTOM", false, null, null);
        a.setPlanModules("SALA, loyalty,INESISTENTE");
        assertEquals(EnumSet.of(AppModule.SALA, AppModule.LOYALTY), SubscriptionRules.entitlements(a, NOW).modules());
    }

    @Test
    void soloSospesoOCancellatoBloccaLAccesso() {
        AgencyJpa a = agency("SALA", false, null, NOW.minusDays(5));
        AgencyAdminInfoJpa info = new AgencyAdminInfoJpa(1L);
        info.setSubscriptionStatus(SubscriptionStatus.SUSPENDED);
        assertTrue(SubscriptionRules.isBlocked(a, info, NOW));
        info.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
        assertFalse(SubscriptionRules.isBlocked(a, info, NOW));
    }

    @Test
    void formatModulesERoundTrip() {
        String csv = SubscriptionRules.formatModules(EnumSet.of(AppModule.AI, AppModule.SALA));
        assertEquals("SALA,AI", csv);
        assertEquals(EnumSet.of(AppModule.AI, AppModule.SALA), SubscriptionRules.parseModules(csv));
        assertNull(SubscriptionRules.formatModules(EnumSet.noneOf(AppModule.class)));
    }
}
