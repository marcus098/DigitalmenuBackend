package com.modules.authmodule.sso;

/**
 * Accesso SSO non riuscito. {@link #code()} è il motivo che arriva al client ({@code sso_error} sul sito,
 * {@code error} nell'app): login_required, no_access, not_linked, disabled, failed. Il messaggio è solo per il log.
 */
public class SsoException extends RuntimeException {
    /** Tentativo silenzioso (prompt=none) senza sessione su Account Axiom. */
    public static final String LOGIN_REQUIRED = "login_required";
    /** Nessun ruolo DineUp sull'Account Axiom, o ruolo che non corrisponde a quello dell'utente del locale. */
    public static final String NO_ACCESS = "no_access";
    /** Nessun utente DineUp collegato o collegabile (stessa email verificata). */
    public static final String NOT_LINKED = "not_linked";
    /** Utente eliminato, locale eliminato o bloccato. */
    public static final String DISABLED = "disabled";
    public static final String FAILED = "failed";

    private final String code;

    public SsoException(String code, String message) {
        super(message);
        this.code = code;
    }

    public SsoException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
