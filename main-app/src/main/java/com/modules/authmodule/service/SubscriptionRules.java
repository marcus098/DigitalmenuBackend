package com.modules.authmodule.service;

import com.modules.authmodule.model.AgencyJpa;
import com.modules.authmodule.model.subscription.AppModule;
import com.modules.authmodule.model.subscription.Entitlements;
import com.modules.authmodule.model.subscription.PlanCode;
import com.modules.authmodule.model.superadmin.AgencyAdminInfoJpa;
import com.modules.authmodule.model.superadmin.SubscriptionStatus;

import java.time.OffsetDateTime;
import java.util.EnumSet;
import java.util.Set;

/** Regole di accesso legate all'abbonamento del locale: unico punto usato da login, checkToken e pannello superadmin. */
public final class SubscriptionRules {

    private SubscriptionRules() {
    }

    /**
     * true se i membri del locale non possono accedere (login 402): solo stato SUSPENDED/CANCELLED impostato dal
     * superadmin. Un abbonamento o una prova scaduti NON bloccano più: il locale scende al pacchetto gratuito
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
     * Pacchetto e moduli in vigore adesso.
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
