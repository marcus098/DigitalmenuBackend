package com.modules.mainapp.entitlement;

import com.modules.authmodule.model.subscription.AppModule;

/** La funzione richiesta appartiene a un modulo che il pacchetto del locale non include. */
public class ModuleNotActiveException extends RuntimeException {

    public static final String ERROR_CODE = "MODULE_NOT_ACTIVE";

    private final AppModule module;

    public ModuleNotActiveException(AppModule module) {
        super("Funzione non inclusa nel pacchetto del locale");
        this.module = module;
    }

    public AppModule getModule() {
        return module;
    }
}
