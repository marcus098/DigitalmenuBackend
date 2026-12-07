package com.modules.authmodule.model.subscription;

import java.time.OffsetDateTime;
import java.util.Set;

/**
 * Cosa può usare un locale in questo momento.
 * plan = pacchetto in vigore (dopo prova e scadenze), trial = prova gratuita in corso con tutti i moduli,
 * endsAt = fine della prova o dell'abbonamento (null = nessuna scadenza).
 */
public record Entitlements(PlanCode plan, Set<AppModule> modules, boolean trial, OffsetDateTime endsAt) {

    public boolean has(AppModule module) {
        return modules.contains(module);
    }

    public boolean hasAny(AppModule... wanted) {
        for (AppModule m : wanted) {
            if (modules.contains(m)) return true;
        }
        return false;
    }
}
