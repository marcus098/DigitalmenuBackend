package com.modules.mainapp.entitlement;

import com.modules.authmodule.model.AgencyJpa;
import com.modules.authmodule.model.subscription.AppModule;
import com.modules.authmodule.model.subscription.Entitlements;
import com.modules.authmodule.model.superadmin.AgencyAdminInfoJpa;
import com.modules.authmodule.repository.AgencyRepository;
import com.modules.authmodule.repository.UserRepository;
import com.modules.authmodule.repository.superadmin.AgencyAdminInfoRepository;
import com.modules.authmodule.service.SubscriptionRules;
import com.modules.servletconfiguration.model.CustomUserDetails;
import com.modules.servletconfiguration.security.AuthenticatedUserProvider;
import com.modules.tablemodule.repository.TableEntityRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.Optional;

/** Pacchetto e moduli attivi di un locale: usato dal filtro sugli endpoint e dalle API che li espongono al frontend. */
@Service
public class EntitlementService {

    @Autowired
    private AgencyRepository agencyRepository;
    @Autowired
    private AuthenticatedUserProvider authUserProvider;
    @Autowired
    private TableEntityRepository tableRepository;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private AgencyAdminInfoRepository adminInfoRepository;

    /** Locale dell'utente autenticato. */
    public Entitlements current() {
        return forStaffOf(authUserProvider.getAgencyId()).orElseThrow();
    }

    /**
     * Per una richiesta dello staff di quel locale. L'accesso di supporto di Axiom vede e usa tutto ciò che il pacchetto
     * prevede anche se il locale è sospeso: serve proprio a sistemarlo.
     */
    public Optional<Entitlements> forStaffOf(long idAgency) {
        CustomUserDetails details = authUserProvider.getCurrentDetails();
        if (details == null || !details.isImpersonated()) return forAgency(idAgency);
        return agencyRepository.findByIdAndDeleted(idAgency, false)
                .map(a -> SubscriptionRules.entitlements(a, OffsetDateTime.now()));
    }

    public Optional<Entitlements> forAgency(long idAgency) {
        return agencyRepository.findByIdAndDeleted(idAgency, false).map(this::of);
    }

    /** {@code localname}: nome del locale o, come accettano gli endpoint pubblici, username di un suo utente. */
    public Optional<Entitlements> forLocalname(String localname) {
        if (localname == null || localname.isBlank()) return Optional.empty();
        return agencyRepository.findByNameAndDeleted(localname, false)
                .or(() -> userRepository.findByUsernameAndDeleted(localname, false)
                        .filter(u -> u.getIdAgency() != null)
                        .flatMap(u -> agencyRepository.findByIdAndDeleted(u.getIdAgency(), false)))
                .map(this::of);
    }

    private Entitlements of(AgencyJpa agency) {
        return SubscriptionRules.entitlements(agency, adminInfo(agency.getId()), OffsetDateTime.now());
    }

    private AgencyAdminInfoJpa adminInfo(long idAgency) {
        return adminInfoRepository.findById(idAgency).orElse(null);
    }

    /** Locale sospeso o disdetto da Axiom. */
    public boolean isBlocked(long idAgency) {
        return SubscriptionRules.isBlocked(null, adminInfo(idAgency), OffsetDateTime.now());
    }

    public boolean agencyHas(long idAgency, AppModule module) {
        return forAgency(idAgency).map(e -> e.has(module)).orElse(false);
    }

    /** Per gli endpoint pubblici che conoscono solo il tavolo: lancia se il locale del tavolo non ha il modulo. */
    public void requireForTable(long tableId, AppModule module) {
        requireForAgency(tableRepository.findById(tableId).map(t -> t.getIdAgency()).orElse(null), module);
    }

    /** null = tavolo o sessione inesistente: ci pensa il servizio a rispondere 404. */
    public void requireForAgency(Long idAgency, AppModule module) {
        if (idAgency != null && !agencyHas(idAgency, module)) {
            throw new ModuleNotActiveException(module);
        }
    }

    /** Per gli endpoint pubblici che ricevono il nome del locale nel corpo della richiesta. */
    public void requireForLocalname(String localname, AppModule module) {
        Optional<Entitlements> e = forLocalname(localname);
        if (e.isPresent() && !e.get().has(module)) {
            throw new ModuleNotActiveException(module);
        }
    }
}
