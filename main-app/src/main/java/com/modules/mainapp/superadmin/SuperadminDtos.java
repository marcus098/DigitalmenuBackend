package com.modules.mainapp.superadmin;

import com.modules.common.responses.AuthResponse;

import java.util.List;

/** Contratto JSON delle API /api/superadmin/** (date sempre come stringhe ISO-8601 o null). */
public final class SuperadminDtos {

    private SuperadminDtos() {
    }

    public record AgencySummary(
            long id,
            String name,
            String localname,
            String adminEmail,
            String adminName,
            String phone,
            String createdAt,
            String activeFrom,
            String subscriptionNumber,
            String plan,
            /** Pacchetto assegnato (FREE, BASE, SALA, COMPLETO, CUSTOM) o null per i locali nati prima dei pacchetti. */
            String planCode,
            /** Moduli scelti per il pacchetto CUSTOM. */
            List<String> planModules,
            /** Pacchetto e moduli in vigore adesso, dopo prova, scadenze e sospensione. */
            String effectivePlan,
            List<String> effectiveModules,
            String subscriptionStatus,
            boolean trial,
            String trialEndAt,
            String billingEndAt,
            /** Fine del Base gratuito, com'è salvata (anche se c'è un pacchetto a pagamento); null = nessuna data. */
            String baseFreeUntil,
            /** Da contattare: Base gratuito finito o Base a pagamento scaduto, senza altro pacchetto valido, prova o disdetta. */
            boolean baseDue,
            boolean blocked,
            String paymentProvider,
            long tablesCount,
            long waitersCount,
            String lastOrderAt,
            long ordersLast30Days,
            long notesCount,
            boolean deleted
    ) {
    }

    public record Note(long id, String text, String authorName, String authorEmail, String createdAt, boolean pinned) {
    }

    public record AuditEntry(long id, String superadminEmail, Long idAgency, String agencyName, String action,
                             String detail, String ip, String createdAt) {
    }

    public record UserRow(long id, String username, String email, String role, String name, String surname,
                          boolean confirmed, boolean deleted) {
    }

    public record AgencyDetail(AgencySummary summary, List<Note> notes, List<AuditEntry> audit, List<UserRow> users) {
    }

    public record AgencyRef(long id, String name, String localname) {
    }

    public record ImpersonationResponse(String token, String expiresAt, AgencyRef agency, AuthResponse auth) {
    }

    /** baseDue = locali da contattare per il Base a pagamento (vedi AgencySummary.baseDue). */
    public record Stats(long agencies, long active, long trial, long suspended, long cancelled, long blocked,
                        long baseDue, long ordersToday, long ordersLast30Days) {
    }

    // ── request ──

    public static class SubscriptionUpdate {
        private String activeFrom;
        private String subscriptionNumber;
        private String plan;
        private String planCode;
        private List<String> planModules;
        private String subscriptionStatus;
        private Boolean trial;
        private String trialEndAt;
        private String billingEndAt;
        private String baseFreeUntil;
        private boolean baseFreeUntilSent;

        public String getActiveFrom() { return activeFrom; }
        public void setActiveFrom(String activeFrom) { this.activeFrom = activeFrom; }
        public String getSubscriptionNumber() { return subscriptionNumber; }
        public void setSubscriptionNumber(String subscriptionNumber) { this.subscriptionNumber = subscriptionNumber; }
        public String getPlan() { return plan; }
        public void setPlan(String plan) { this.plan = plan; }
        public String getPlanCode() { return planCode; }
        public void setPlanCode(String planCode) { this.planCode = planCode; }
        public List<String> getPlanModules() { return planModules; }
        public void setPlanModules(List<String> planModules) { this.planModules = planModules; }
        public String getSubscriptionStatus() { return subscriptionStatus; }
        public void setSubscriptionStatus(String subscriptionStatus) { this.subscriptionStatus = subscriptionStatus; }
        public Boolean getTrial() { return trial; }
        public void setTrial(Boolean trial) { this.trial = trial; }
        public String getTrialEndAt() { return trialEndAt; }
        public void setTrialEndAt(String trialEndAt) { this.trialEndAt = trialEndAt; }
        public String getBillingEndAt() { return billingEndAt; }
        public void setBillingEndAt(String billingEndAt) { this.billingEndAt = billingEndAt; }
        public String getBaseFreeUntil() { return baseFreeUntil; }
        public void setBaseFreeUntil(String baseFreeUntil) { this.baseFreeUntil = baseFreeUntil; this.baseFreeUntilSent = true; }
        /** false = campo assente nella richiesta (pannello non ancora aggiornato): la data salvata non si tocca. */
        boolean baseFreeUntilSent() { return baseFreeUntilSent; }
    }

    public record NoteCreate(String text, Boolean pinned) {
    }

    public record NotePatch(Boolean pinned) {
    }

    public record ImpersonateRequest(String reason) {
    }

    /** Nuovo locale demo (vedi DemoVenueService). ownerEmail: una casella della piattaforma, non quella del locale. */
    public record DemoVenueCreate(String localname, String name, String ownerEmail, String sitePassword, Integer trialDays) {
    }

    /** Passaggio di un locale demo al titolare vero. */
    public record DemoVenueActivate(String ownerEmail, String ownerName, String ownerSurname, String ownerPhone) {
    }

    /** password: provvisoria, restituita solo qui e mai registrata. */
    public record DemoVenueActivated(String email, String password) {
        @Override
        public String toString() {
            return "DemoVenueActivated[email=" + email + "]";
        }
    }

    public record DemoVenueCreated(long id, String localname, String trialEndAt) {
    }
}
