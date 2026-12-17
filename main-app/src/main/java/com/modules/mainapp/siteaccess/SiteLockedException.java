package com.modules.mainapp.siteaccess;

/** Sito del locale protetto da password e richiesta senza token valido: 401 {code: SITE_LOCKED}. */
public class SiteLockedException extends RuntimeException {

    public SiteLockedException() {
        super("Anteprima riservata: serve la password");
    }
}
