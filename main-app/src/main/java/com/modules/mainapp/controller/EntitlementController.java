package com.modules.mainapp.controller;

import com.modules.authmodule.model.AgencyJpa;
import com.modules.authmodule.model.subscription.AppModule;
import com.modules.authmodule.repository.AgencyRepository;
import com.modules.authmodule.service.SubscriptionRules;
import com.modules.authmodule.model.subscription.Entitlements;
import com.modules.mainapp.entitlement.EntitlementService;
import com.modules.servletconfiguration.security.AuthenticatedUserProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Pacchetto e moduli attivi: la dashboard e l'app li usano per mostrare o nascondere le sezioni. */
@CrossOrigin(origins = "*")
@RestController
public class EntitlementController {

    @Autowired
    private EntitlementService entitlementService;

    @Autowired
    private AgencyRepository agencyRepository;

    @Autowired
    private AuthenticatedUserProvider authUserProvider;

    /**
     * Locale dell'utente autenticato: {plan, modules, trial, endsAt, baseFreeUntil, baseDue}.
     * baseFreeUntil = fino a quando il Base è gratis (null se non c'è una data o c'è già un pacchetto a pagamento);
     * baseDue = quella data è passata e il locale non paga niente né è in prova: solo un avviso, nessuna funzione tolta.
     */
    @GetMapping("/api/entitlements")
    public ResponseEntity<Map<String, Object>> mine() {
        Entitlements e = entitlementService.current();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("plan", e.plan().name());
        body.put("modules", names(e));
        body.put("trial", e.trial());
        body.put("endsAt", e.endsAt() != null ? e.endsAt().toString() : null);
        AgencyJpa agency = agencyRepository.findByIdAndDeleted(authUserProvider.getAgencyId(), false).orElseThrow();
        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime baseFreeUntil = SubscriptionRules.baseFreeUntil(agency, now);
        body.put("baseFreeUntil", baseFreeUntil != null ? baseFreeUntil.toString() : null);
        body.put("baseDue", SubscriptionRules.baseDue(agency, now));
        return ResponseEntity.ok(body);
    }

    /** Menu pubblico: solo i moduli attivi (niente dati commerciali). */
    @GetMapping("/api/public/entitlements/{localname}")
    public ResponseEntity<Map<String, Object>> ofVenue(@PathVariable String localname) {
        return entitlementService.forLocalname(localname)
                .map(e -> ResponseEntity.ok(Map.<String, Object>of("modules", names(e))))
                .orElseGet(() -> ResponseEntity.status(404).body(Map.of("error", "VENUE_NOT_FOUND")));
    }

    /**
     * Sito del locale su sottodominio: dall'etichetta del nome host (es. "da-mario" in da-mario.esempio.it) al nome
     * del locale usato negli URL e nelle API. 404 se nessun locale combacia o se più di uno combacia.
     */
    @GetMapping("/api/public/venue-host/{label}")
    public ResponseEntity<Map<String, Object>> byHostLabel(@PathVariable String label) {
        String clean = label == null ? "" : label.trim().toLowerCase(java.util.Locale.ROOT);
        if (!clean.matches("[a-z0-9][a-z0-9-]{0,62}")) {
            return ResponseEntity.status(404).body(Map.of("error", "VENUE_NOT_FOUND"));
        }
        List<AgencyJpa> found = agencyRepository.findByHostLabel(clean);
        if (found.size() != 1) {
            return ResponseEntity.status(404).body(Map.of("error", "VENUE_NOT_FOUND"));
        }
        return ResponseEntity.ok(Map.of("localname", found.get(0).getName()));
    }

    private static List<String> names(Entitlements e) {
        return e.modules().stream().map(AppModule::name).sorted().toList();
    }
}
