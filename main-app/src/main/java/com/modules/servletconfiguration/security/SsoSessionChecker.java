package com.modules.servletconfiguration.security;

import java.time.Instant;

/**
 * Collegamento tra il filtro JWT (e il rinnovo del token) e le sessioni dell'accesso con Account Axiom, implementato
 * da {@code com.modules.authmodule.sso.SsoSessionService}: il filtro non dipende dai repository.
 */
public interface SsoSessionChecker {

    /** true se la sessione esiste, appartiene all'utente con quel sid e non è revocata né scaduta. */
    boolean isActive(long sessionId, long userId, String sid);

    /** Rinnovo del token: allunga la sessione fino a {@code newExpiresAt}, solo se ancora attiva. */
    boolean extend(long sessionId, Instant newExpiresAt);
}
