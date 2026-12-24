package com.modules.authmodule.model.subscription;

import java.util.EnumSet;
import java.util.Set;

/**
 * Pacchetto commerciale del locale. FREE e BASE danno le stesse funzioni (nessun modulo): BASE è il Base a pagamento,
 * dopo i mesi gratuiti (agencies.base_free_until). CUSTOM = moduli scelti uno per uno (agencies.plan_modules).
 */
public enum PlanCode {
    FREE, BASE, SALA, COMPLETO, CUSTOM;

    /** Moduli inclusi nel pacchetto; per CUSTOM quelli scelti dal superadmin. */
    public Set<AppModule> modules(Set<AppModule> custom) {
        return switch (this) {
            case FREE, BASE -> EnumSet.noneOf(AppModule.class);
            case SALA -> EnumSet.of(AppModule.SALA);
            case COMPLETO -> EnumSet.allOf(AppModule.class);
            case CUSTOM -> custom == null || custom.isEmpty() ? EnumSet.noneOf(AppModule.class) : EnumSet.copyOf(custom);
        };
    }

    public static PlanCode parse(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return PlanCode.valueOf(value.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
