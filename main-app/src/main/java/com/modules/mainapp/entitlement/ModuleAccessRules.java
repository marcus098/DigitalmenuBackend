package com.modules.mainapp.entitlement;

import com.modules.authmodule.model.subscription.AppModule;

import java.util.List;

import static com.modules.authmodule.model.subscription.AppModule.*;

/**
 * Quale modulo serve per ogni gruppo di endpoint (basta uno dei moduli elencati).
 * Ciò che non compare qui è di base e resta disponibile anche nel pacchetto gratuito: menu, categorie, ingredienti,
 * sito vetrina, QR, lingue, file, profilo.
 */
final class ModuleAccessRules {

    record Rule(String prefix, AppModule[] anyOf) {
    }

    private static Rule rule(String prefix, AppModule... anyOf) {
        return new Rule(prefix, anyOf);
    }

    /** Chiamate fatte da dispositivi o provider con un token nel percorso: nessun locale da controllare qui. */
    static final List<String> EXCLUDED = List.of(
            "/api/payments/webhook/",
            "/api/printers/cloudprnt/",
            "/api/printers/bridge/");

    /** In ordine: vince il primo prefisso che combacia. */
    static final List<Rule> RULES = List.of(
            // sala
            rule("/api/tables", SALA),
            rule("/api/esl", SALA),
            rule("/api/public/sessions", SALA),
            // ordini, stampanti e staff servono sia alla sala sia ad asporto e domicilio
            rule("/api/orders", SALA, ONLINE),
            rule("/api/printers", SALA, ONLINE),
            rule("/api/waiters", SALA, ONLINE),
            rule("/api/users/getWaiters", SALA, ONLINE),
            rule("/api/users/getInviteUrlWaiter", SALA, ONLINE),
            // online
            rule("/api/payments", ONLINE),
            rule("/api/reservations", ONLINE),
            rule("/api/delivery", ONLINE),
            rule("/api/takeaway", ONLINE),
            rule("/api/public/payments", ONLINE),
            rule("/api/public/reservations", ONLINE),
            rule("/api/public/delivery", ONLINE),
            rule("/api/public/takeaway", ONLINE),
            rule("/api/public/orders/takeaway", ONLINE),
            rule("/api/public/orders/delivery", ONLINE),
            rule("/api/public/geo", ONLINE),
            // fedeltà
            rule("/api/cards", LOYALTY),
            // AI
            rule("/api/ai", AI));

    private ModuleAccessRules() {
    }

    static AppModule[] required(String path) {
        for (String excluded : EXCLUDED) {
            if (path.startsWith(excluded)) return null;
        }
        for (Rule r : RULES) {
            if (path.equals(r.prefix()) || path.startsWith(r.prefix() + "/")) return r.anyOf();
        }
        return null;
    }
}
