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
import java.util.List;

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

    // ── locale sospeso o disdetto ────────────────────────────────────────────

    @Test
    void localeBloccatoNonHaModuli_eRimessoAttivoTornaComEra() {
        AgencyAdminInfoJpa info = new AgencyAdminInfoJpa(1L);
        for (AgencyJpa a : List.of(agency("COMPLETO", false, null, null), agency(null, false, null, null),
                agency("FREE", true, NOW.plusDays(10), NOW.plusDays(10)))) {
            Entitlements before = SubscriptionRules.entitlements(a, null, NOW);
            assertEquals(EnumSet.allOf(AppModule.class), before.modules());
            for (SubscriptionStatus s : List.of(SubscriptionStatus.SUSPENDED, SubscriptionStatus.CANCELLED)) {
                info.setSubscriptionStatus(s);
                assertTrue(SubscriptionRules.entitlements(a, info, NOW).modules().isEmpty());
                assertFalse(SubscriptionRules.entitlements(a, info, NOW).trial());
            }
            info.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
            assertEquals(before, SubscriptionRules.entitlements(a, info, NOW));
        }
    }

    // ── Base gratis per 6 mesi, poi a pagamento ──────────────────────────────

    @Test
    void baseAPagamentoNonHaModuliEScadutoTornaGratuito() {
        Entitlements e = SubscriptionRules.entitlements(agency("BASE", false, null, NOW.plusDays(30)), NOW);
        assertEquals(PlanCode.BASE, e.plan());
        assertTrue(e.modules().isEmpty());
        assertEquals(NOW.plusDays(30), e.endsAt());
        assertEquals(PlanCode.FREE, SubscriptionRules.entitlements(agency("BASE", false, null, NOW.minusDays(1)), NOW).plan());
    }

    @Test
    void chiCominciaHaSeiMesiAFineGiornataOraItaliana() {
        assertEquals(OffsetDateTime.parse("2027-06-05T23:59:59+02:00"), SubscriptionRules.newBaseFreeUntil(NOW));
        // a Greenwich è ancora il 5, in Italia è già il 6
        assertEquals(OffsetDateTime.parse("2027-06-06T23:59:59+02:00"),
                SubscriptionRules.newBaseFreeUntil(OffsetDateTime.parse("2026-12-05T23:30:00Z")));
        assertEquals(OffsetDateTime.parse("2027-02-28T23:59:59+01:00"),
                SubscriptionRules.newBaseFreeUntil(OffsetDateTime.parse("2026-08-31T10:00:00+02:00")));
    }

    private static void assertBase(AgencyJpa a, OffsetDateTime until, OffsetDateTime shown, boolean due) {
        a.setBaseFreeUntil(until);
        assertEquals(shown, SubscriptionRules.baseFreeUntil(a, NOW));
        assertEquals(due, SubscriptionRules.baseDue(a, NOW));
    }

    @Test
    void daPagareSoloFinitiIMesiGratuitiSenzaPacchettoNeProva() {
        OffsetDateTime past = NOW.minusDays(1), future = NOW.plusDays(60);
        // locali già esistenti: nessuna data, non cambia niente
        assertBase(agency("FREE", false, null, null), null, null, false);
        assertBase(agency("FREE", false, null, null), future, future, false);
        assertBase(agency("FREE", false, null, null), past, past, true);
        assertBase(agency("FREE", true, NOW.minusDays(150), NOW.minusDays(150)), past, past, true); // prova finita
        assertBase(agency("FREE", true, NOW.plusDays(5), NOW.plusDays(5)), past, past, false);      // prova in corso
        for (String paid : List.of("BASE", "SALA", "COMPLETO", "CUSTOM")) {
            assertBase(agency(paid, false, null, NOW.plusDays(5)), past, null, false);
            assertBase(agency(paid, false, null, null), past, null, false);
            assertBase(agency(paid, false, null, NOW.minusDays(1)), past, past, true);              // pacchetto scaduto
        }
        // Base già pagato e poi scaduto: da pagare anche se la data dei mesi gratuiti non c'è
        assertBase(agency("BASE", false, null, NOW.minusDays(1)), null, null, true);
        assertBase(agency("SALA", false, null, NOW.minusDays(1)), null, null, false);
        // nato prima dei pacchetti: conta la data messa da Axiom, a meno di un abbonamento ancora valido
        assertBase(agency(null, false, null, null), past, past, true);
        assertBase(agency(null, false, null, NOW.plusDays(5)), past, null, false);
    }

    /** Finiti i 6 mesi si sa chi deve pagare, ma il locale continua ad avere quello che aveva. */
    @Test
    void finitiIMesiGratuitiNienteSiSpegne() {
        AgencyJpa a = agency("FREE", false, null, null);
        Entitlements before = SubscriptionRules.entitlements(a, NOW);
        a.setBaseFreeUntil(NOW.minusDays(100));
        assertTrue(SubscriptionRules.baseDue(a, NOW));
        assertEquals(before, SubscriptionRules.entitlements(a, NOW));
    }

    @Test
    void formatModulesERoundTrip() {
        String csv = SubscriptionRules.formatModules(EnumSet.of(AppModule.AI, AppModule.SALA));
        assertEquals("SALA,AI", csv);
        assertEquals(EnumSet.of(AppModule.AI, AppModule.SALA), SubscriptionRules.parseModules(csv));
        assertNull(SubscriptionRules.formatModules(EnumSet.noneOf(AppModule.class)));
    }
}
