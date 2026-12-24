package com.modules.authmodule.service;

import com.modules.authmodule.model.AgencyJpa;
import com.modules.authmodule.model.subscription.AppModule;
import com.modules.authmodule.model.subscription.Entitlements;
import com.modules.authmodule.model.subscription.PlanCode;
import com.modules.authmodule.model.superadmin.AgencyAdminInfoJpa;
import com.modules.authmodule.model.superadmin.SubscriptionStatus;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.EnumSet;
import java.util.Set;

/** Regole di accesso legate all'abbonamento del locale: unico punto usato da login, checkToken e pannello superadmin. */
public final class SubscriptionRules {

    /** Mesi di Base gratuito per un locale nuovo. */
    static final int BASE_FREE_MONTHS = 6;
    private static final ZoneId ROME = ZoneId.of("Europe/Rome");

    private SubscriptionRules() {
    }

    /**
     * true se i membri del locale non possono accedere (login 402) e il locale non riceve ordini, pagamenti né
     * prenotazioni (il menu resta visibile): solo stato SUSPENDED/CANCELLED impostato dal superadmin. Un abbonamento o una prova scaduti NON bloccano più: il locale scende al pacchetto gratuito
     * (vedi {@link #entitlements}).
     */
    public static boolean isBlocked(AgencyJpa agency, AgencyAdminInfoJpa info, OffsetDateTime now) {
        return info != null && info.getSubscriptionStatus() != null && info.getSubscriptionStatus().blocksAccess();
    }

    /** Stato esplicito impostato dal superadmin, altrimenti derivato dal flag trial del locale. */
    public static SubscriptionStatus effectiveStatus(AgencyJpa agency, AgencyAdminInfoJpa info) {
        if (info != null && info.getSubscriptionStatus() != null) {
            return info.getSubscriptionStatus();
        }
        return agency.isTrial() ? SubscriptionStatus.TRIAL : SubscriptionStatus.ACTIVE;
    }

    /**
     * Come {@link #entitlements(AgencyJpa, OffsetDateTime)}, ma un locale sospeso o disdetto non ha nessun modulo: vale
     * tutto ciò che vale già per il pacchetto gratuito. Niente viene salvato: rimesso attivo, tutto torna com'era.
     */
    public static Entitlements entitlements(AgencyJpa agency, AgencyAdminInfoJpa info, OffsetDateTime now) {
        if (isBlocked(agency, info, now)) {
            return new Entitlements(PlanCode.FREE, EnumSet.noneOf(AppModule.class), false, null);
        }
        return entitlements(agency, now);
    }

    /** Fine del Base gratuito per chi comincia oggi: 6 mesi, a fine giornata ora italiana. */
    public static OffsetDateTime newBaseFreeUntil(OffsetDateTime now) {
        LocalDate today = now.atZoneSameInstant(ROME).toLocalDate();
        return today.plusMonths(BASE_FREE_MONTHS).atTime(23, 59, 59).atZone(ROME).toOffsetDateTime();
    }

    /** Pacchetto a pagamento assegnato e non scaduto. Senza pacchetto (locali nati prima) conta solo una scadenza futura. */
    static boolean hasPaidPlan(AgencyJpa agency, OffsetDateTime now) {
        PlanCode plan = PlanCode.parse(agency.getPlanCode());
        OffsetDateTime billingEnd = agency.getBillingEndAt();
        if (plan == null) return !agency.isTrial() && billingEnd != null && !billingEnd.isBefore(now);
        return plan != PlanCode.FREE && (billingEnd == null || !billingEnd.isBefore(now));
    }

    /** Data da mostrare al locale: null se non ne ha una o se ha già un pacchetto a pagamento valido. */
    public static OffsetDateTime baseFreeUntil(AgencyJpa agency, OffsetDateTime now) {
        return hasPaidPlan(agency, now) ? null : agency.getBaseFreeUntil();
    }

    /**
     * Il Base gratuito è finito, o il Base a pagamento è scaduto, e il locale non paga niente né è in prova: va
     * contattato per i 5 euro al mese. Serve solo a saperlo e a dirlo, non toglie nessuna funzione.
     */
    public static boolean baseDue(AgencyJpa agency, OffsetDateTime now) {
        if (hasPaidPlan(agency, now) || entitlements(agency, now).trial()) return false;
        if (PlanCode.parse(agency.getPlanCode()) == PlanCode.BASE) return true;
        OffsetDateTime until = agency.getBaseFreeUntil();
        return until != null && until.isBefore(now);
    }

    /** {@link #baseDue(AgencyJpa, OffsetDateTime)} per il pannello superadmin: chi ha disdetto non va più contattato. */
    public static boolean baseDue(AgencyJpa agency, AgencyAdminInfoJpa info, OffsetDateTime now) {
        return effectiveStatus(agency, info) != SubscriptionStatus.CANCELLED && baseDue(agency, now);
    }

    /**
     * Pacchetto e moduli in vigore adesso, senza guardare se il locale è sospeso.
     * <ul>
     *   <li>plan_code null (locale nato prima dei pacchetti): tutto attivo, come allora; solo un abbonamento
     *       non in prova e scaduto scende al gratuito (prima bloccava il login).</li>
     *   <li>prova in corso (trial e trialEndAt nel futuro): tutti i moduli.</li>
     *   <li>pacchetto a pagamento con billingEndAt passato: gratuito.</li>
     *   <li>altrimenti i moduli del pacchetto.</li>
     * </ul>
     */
    public static Entitlements entitlements(AgencyJpa agency, OffsetDateTime now) {
        PlanCode plan = PlanCode.parse(agency.getPlanCode());
        OffsetDateTime billingEnd = agency.getBillingEndAt();
        boolean billingExpired = billingEnd != null && billingEnd.isBefore(now);

        if (plan == null) {
            if (!agency.isTrial() && billingExpired) {
                return new Entitlements(PlanCode.FREE, EnumSet.noneOf(AppModule.class), false, null);
            }
            return new Entitlements(PlanCode.COMPLETO, EnumSet.allOf(AppModule.class), false, billingEnd);
        }

        OffsetDateTime trialEnd = agency.getTrialEndAt();
        if (agency.isTrial() && trialEnd != null && trialEnd.isAfter(now)) {
            return new Entitlements(PlanCode.COMPLETO, EnumSet.allOf(AppModule.class), true, trialEnd);
        }
        if (plan == PlanCode.FREE || billingExpired) {
            return new Entitlements(PlanCode.FREE, EnumSet.noneOf(AppModule.class), false, null);
        }
        return new Entitlements(plan, plan.modules(parseModules(agency.getPlanModules())), false, billingEnd);
    }

    /** "SALA,AI" → {SALA, AI}; nomi sconosciuti ignorati. */
    public static Set<AppModule> parseModules(String csv) {
        Set<AppModule> out = EnumSet.noneOf(AppModule.class);
        if (csv == null || csv.isBlank()) return out;
        for (String part : csv.split(",")) {
            try {
                out.add(AppModule.valueOf(part.trim().toUpperCase(java.util.Locale.ROOT)));
            } catch (IllegalArgumentException ignored) {
                // modulo rimosso o scritto male: non attivo
            }
        }
        return out;
    }

    public static String formatModules(Set<AppModule> modules) {
        if (modules == null || modules.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (AppModule m : AppModule.values()) {
            if (modules.contains(m)) {
                if (sb.length() > 0) sb.append(',');
                sb.append(m.name());
            }
        }
        return sb.toString();
    }
}
