package com.modules.mainapp.entitlement;

import com.modules.authmodule.model.AgencyJpa;
import com.modules.authmodule.model.subscription.AppModule;
import com.modules.authmodule.model.subscription.Entitlements;
import com.modules.authmodule.repository.AgencyRepository;
import com.modules.authmodule.service.SubscriptionRules;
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

    /** Locale dell'utente autenticato. */
    public Entitlements current() {
        return forAgency(authUserProvider.getAgencyId()).orElseThrow();
    }

    public Optional<Entitlements> forAgency(long idAgency) {
        return agencyRepository.findByIdAndDeleted(idAgency, false).map(EntitlementService::of);
    }

    public Optional<Entitlements> forLocalname(String localname) {
        if (localname == null || localname.isBlank()) return Optional.empty();
        return agencyRepository.findByNameAndDeleted(localname, false).map(EntitlementService::of);
    }

    public static Entitlements of(AgencyJpa agency) {
        return SubscriptionRules.entitlements(agency, OffsetDateTime.now());
    }

    public boolean agencyHas(long idAgency, AppModule module) {
        return forAgency(idAgency).map(e -> e.has(module)).orElse(false);
    }

    /** Per gli endpoint pubblici che conoscono solo il tavolo: lancia se il locale del tavolo non ha il modulo. */
    public void requireForTable(long tableId, AppModule module) {
        Long idAgency = tableRepository.findById(tableId).map(t -> t.getIdAgency()).orElse(null);
        // tavolo inesistente: ci pensa il servizio a rispondere 404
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
