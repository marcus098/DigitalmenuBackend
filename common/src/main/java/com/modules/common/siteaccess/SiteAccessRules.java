package com.modules.common.siteaccess;

import java.time.Instant;

/**
 * Decisione unica (main-app e webflux) su chi può vedere il sito di un locale protetto da password.
 * Senza password (hash null o vuoto) il sito è pubblico come sempre.
 */
public final class SiteAccessRules {

    /** Chi sta facendo la richiesta: locale dell'utente autenticato (null se anonimo) e se è superadmin. */
    public record Viewer(Long idAgency, boolean superadmin) {
        public static final Viewer ANONYMOUS = new Viewer(null, false);
    }

    private SiteAccessRules() {
    }

    public static boolean isProtected(String passwordHash) {
        return passwordHash != null && !passwordHash.isBlank();
    }

    /**
     * True se la richiesta può vedere il sito del locale {@code idAgency}: sito non protetto, superadmin,
     * titolare o cameriere dello stesso locale, oppure token di accesso valido per quel locale.
     */
    public static boolean isAllowed(String passwordHash, long idAgency, Viewer viewer, String token,
                                    SiteAccessToken tokens, Instant now) {
        if (!isProtected(passwordHash)) return true;
        if (viewer != null) {
            if (viewer.superadmin()) return true;
            if (viewer.idAgency() != null && viewer.idAgency() == idAgency) return true;
        }
        return token != null && tokens != null && tokens.isValid(token, idAgency, now);
    }

    /** Corpo JSON della risposta 401 per il sito bloccato. */
    public static String lockedJson() {
        return "{\"code\":\"" + SiteAccessToken.LOCKED_CODE + "\",\"message\":\"Anteprima riservata: serve la password\"}";
    }
}
