package com.modules.authmodule.sso;

import com.modules.authmodule.model.SsoSession;
import com.modules.authmodule.model.User;
import com.modules.authmodule.repository.UserRepository;
import com.modules.authmodule.service.AuthService;
import com.modules.common.logs.errorlog.ErrorLog;
import com.modules.common.responses.AuthResponse;
import com.modules.common.responses.DataResponse;
import com.modules.servletconfiguration.security.JwtService;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.modules.common.utilities.Constants.NO_CHECK;

/**
 * Accesso con "Account Axiom" (Authorization Code con PKCE S256, state e nonce, client confidenziale): il backend
 * parla con Keycloak e alla fine emette il suo JWT HS256 (stessa risposta del login con password, AuthService), che il
 * sito o l'app ottengono scambiando un codice monouso. Contratto degli endpoint in docs/SSO.md e in SsoController.
 */
@Service
public class SsoService {
    public static final String STATE_COOKIE = "dm_sso_state";
    public static final String COOKIE_PATH = "/api/auth/public/sso";
    /** Pagina di ritorno predefinita del sito: "/" = home prevista per il ruolo. */
    static final String DEFAULT_FROM = "/";
    private static final int MAX_FROM = 512;
    /** Errori del provider per un tentativo silenzioso (prompt=none) che richiede l'interazione dell'utente. */
    private static final Set<String> INTERACTION_ERRORS = Set.of("login_required", "interaction_required",
            "consent_required", "account_selection_required");

    /** Chi ha avviato il login: il sito (redirect su /sso/callback) o l'app DineUp Sala (dineupsala://sso). */
    public enum Client {
        WEB, APP;

        /** "app" = app, qualsiasi altro valore (o nessuno) = sito. */
        public static Client parse(String value) {
            return "app".equalsIgnoreCase(value == null ? "" : value.trim()) ? APP : WEB;
        }

        String cookiePrefix() {
            return this == APP ? "app" : "web";
        }
    }

    /** Codice monouso non valido, scaduto o già usato (400). */
    public static class InvalidCodeException extends RuntimeException {
        public InvalidCodeException(String message) {
            super(message);
        }
    }

    @Autowired
    private SsoConfig config;
    @Autowired
    private OidcProvider provider;
    @Autowired
    private SsoStateStore stateStore;
    @Autowired
    private SsoCodeStore codeStore;
    @Autowired
    private SsoAccountService accountService;
    @Autowired
    private SsoSessionService sessionService;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private AuthService authService;
    @Autowired
    private JwtService jwtService;
    /** Durata del JWT: la sessione SSO dura quanto il token e si allunga con i rinnovi. */
    @Value("${jwt.application.jwt_expiration:86400000}")
    private long jwtExpiration;

    public boolean enabled() {
        return config.enabled();
    }

    /** 404 quando l'SSO è spento: gli endpoint non esistono. */
    public void requireEnabled() {
        if (!config.enabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Not found");
        }
    }

    // ------------------------------------------------------------------ /login

    /** URL di autorizzazione di Keycloak; salva state, nonce e verificatore PKCE e lega lo state al browser (cookie). */
    public String startLogin(Client client, String from, boolean silent, HttpServletRequest request, HttpServletResponse response) {
        requireEnabled();
        String safeFrom = safeFrom(from);
        String state = SsoCodeStore.randomUrlSafe(32);
        String nonce = SsoCodeStore.randomUrlSafe(32);
        String verifier = SsoCodeStore.randomUrlSafe(48);
        String url;
        try {
            url = provider.authorizationUrl(state, nonce, pkceChallenge(verifier), silent);
            stateStore.put(state, verifier, nonce, safeFrom, client, silent);
        } catch (SsoException e) {
            ErrorLog.logger.warn("Login SSO non avviato: {}", e.getMessage());
            return errorRedirect(client, SsoException.FAILED);
        }
        // Lo state è legato al browser che ha iniziato il login (anche il browser di sistema dell'app conserva i cookie
        // per tutta la sessione di autenticazione). Il prefisso dice dove tornare se lo state non è più valido.
        response.addHeader(HttpHeaders.SET_COOKIE,
                stateCookie(client.cookiePrefix() + "." + state, request.isSecure(), SsoStateStore.TTL.toSeconds()).toString());
        return url;
    }

    // ------------------------------------------------------------------ /callback

    /** Gestisce il ritorno da Keycloak e restituisce l'URL (sito o app) a cui reindirizzare. */
    public String callback(String code, String state, String error, HttpServletRequest request, HttpServletResponse response) {
        requireEnabled();
        String cookie = readCookie(request, STATE_COOKIE);
        response.addHeader(HttpHeaders.SET_COOKIE, stateCookie("", request.isSecure(), 0).toString());
        Client cookieClient = cookie != null && cookie.startsWith("app.") ? Client.APP : Client.WEB;
        String cookieState = cookie == null ? null : cookie.substring(cookie.indexOf('.') + 1);

        SsoStateStore.PendingLogin pending = stateStore.consume(state);
        if (pending == null) {
            return fail(cookieClient, new SsoException(SsoException.FAILED, "State sconosciuto o scaduto"));
        }
        Client client = pending.client();
        if (cookieState == null || !constantTimeEquals(cookieState, state)) {
            return fail(client,
                    new SsoException(SsoException.FAILED, "State non legato a questo browser (cookie assente o diverso)"));
        }
        if (error != null && !error.isBlank()) {
            if (pending.silent() && INTERACTION_ERRORS.contains(error)) {
                // Tentativo silenzioso senza sessione su Account Axiom: normale, il client mostra il pulsante
                return errorRedirect(client, SsoException.LOGIN_REQUIRED);
            }
            String safeError = error.replaceAll("[^A-Za-z0-9_.-]", "");
            return fail(client, new SsoException(SsoException.FAILED, "Keycloak ha risposto con errore " + safeError));
        }
        if (code == null || code.isBlank()) {
            return fail(client, new SsoException(SsoException.FAILED, "Callback senza codice"));
        }
        try {
            OidcProvider.Tokens tokens = provider.exchangeCode(code, pending.codeVerifier());
            Jwt idToken = provider.validateIdToken(tokens.idToken(), pending.nonce());
            Map<String, Object> accessClaims = null;
            if (tokens.accessToken() != null && SsoIdentity.resolveRoles(idToken.getClaims(), config.clientId()).isEmpty()) {
                // Ruoli del client non nell'ID token (mapper predefinito di Keycloak): si leggono dall'access token
                try {
                    accessClaims = provider.validateAccessToken(tokens.accessToken()).getClaims();
                } catch (SsoException e) {
                    ErrorLog.logger.info("Access token SSO non leggibile per i ruoli: {}", e.getMessage());
                }
            }
            SsoIdentity identity = SsoIdentity.from(idToken.getClaims(), accessClaims, config.clientId());
            String sid = idToken.getClaimAsString("sid");
            if (sid == null || sid.isBlank()) {
                // Senza sid il back-channel logout funziona solo per sub: sessione con un identificativo locale
                sid = "local:" + UUID.randomUUID();
            }
            User user;
            SsoSession session;
            try {
                user = accountService.resolveAndLink(identity);
                session = sessionService.create(user, sid, tokens.idToken(), Instant.now().plusMillis(jwtExpiration));
            } catch (SsoException e) {
                throw e;
            } catch (RuntimeException e) {
                throw new SsoException(SsoException.FAILED, "Collegamento dell'utente non riuscito ("
                        + e.getClass().getSimpleName() + ")", e);
            }
            String oneTimeCode = codeStore.issue(new SsoCodeStore.Grant(user.getId(), session.getId(), sid));
            ErrorLog.logger.info("Accesso con Account Axiom riuscito per l'utente {} ({})", user.getId(), client);
            return client == Client.APP
                    ? config.appReturnUrl() + "?code=" + enc(oneTimeCode)
                    : config.webBase() + "/sso/callback?code=" + enc(oneTimeCode) + "&from=" + enc(pending.from());
        } catch (SsoException e) {
            return fail(client, e);
        }
    }

    // ------------------------------------------------------------------ /exchange

    /**
     * Codice monouso → stessa risposta del login con password ({@link AuthService#authenticatedLogin}): 200 con il
     * token legato alla sessione SSO, oppure 408/406/402 come il login con password (la sessione SSO viene revocata).
     */
    public AuthResponse exchange(String code) {
        requireEnabled();
        SsoCodeStore.Grant grant = codeStore.consume(code);
        if (grant == null) {
            throw new InvalidCodeException("Codice di accesso non valido o scaduto. Riprova ad accedere con Account Axiom.");
        }
        User user = userRepository.findByIdAndDeleted(grant.userId(), false).orElse(null);
        if (user == null) {
            sessionService.revoke(grant.sessionId());
            throw new InvalidCodeException("Utente non più disponibile. Riprova ad accedere con Account Axiom.");
        }
        AuthResponse auth;
        try {
            DataResponse<AuthResponse> r = authService.authenticatedLogin(user, new JwtService.SsoClaims(grant.sessionId(), grant.sid()));
            auth = r.getData();
        } catch (RuntimeException e) {
            // Stessa risposta del login con password in caso di errore imprevisto
            ErrorLog.logger.error("Errore scambio codice SSO per l'utente {}", user.getId(), e);
            auth = new AuthResponse(400, "-1", "-1", "-1", "-1", "-1", -1, false, null, NO_CHECK);
        }
        if (auth == null || auth.getStatus() != 200) {
            // Nessun token emesso (email da confermare, cameriere da approvare, locale bloccato): sessione chiusa
            sessionService.revoke(grant.sessionId());
        } else {
            // La sessione dura quanto il token appena emesso
            sessionService.extend(grant.sessionId(), jwtService.extractExpiration(auth.getAccessToken()).toInstant());
        }
        return auth;
    }

    // ------------------------------------------------------------------ logout

    /**
     * Uscita di un token SSO: revoca la sessione e restituisce l'URL di end_session di Keycloak (con id_token_hint e
     * ritorno su /login del sito), o null se l'SSO è spento o il provider non è raggiungibile.
     */
    public String localLogout(JwtService.SsoClaims sso) {
        String idToken = sessionService.idToken(sso.sessionId());
        sessionService.revoke(sso.sessionId());
        if (!config.enabled()) {
            return null;
        }
        try {
            return provider.endSessionUrl(idToken);
        } catch (RuntimeException e) {
            ErrorLog.logger.warn("URL di logout di Account Axiom non disponibile: {}", e.getMessage());
            return null;
        }
    }

    /** Back-channel logout di Keycloak: valida il logout token e revoca le sessioni. Restituisce le sessioni revocate. */
    public int backchannelLogout(String logoutToken) {
        requireEnabled();
        if (logoutToken == null || logoutToken.isBlank() || logoutToken.length() > 16_384) {
            throw new InvalidCodeException("logout_token mancante.");
        }
        Jwt jwt;
        try {
            jwt = provider.validateLogoutToken(logoutToken);
        } catch (SsoException e) {
            ErrorLog.logger.warn("Back-channel logout rifiutato: {}", e.getMessage());
            throw new InvalidCodeException("logout_token non valido.");
        }
        int revoked = sessionService.revokeByProvider(jwt.getClaimAsString("sid"), jwt.getSubject());
        ErrorLog.logger.info("Back-channel logout di Account Axiom: {} sessioni revocate", revoked);
        return revoked;
    }

    // ------------------------------------------------------------------ util

    /**
     * Pagina di ritorno del sito ammessa: percorso interno (inizia con un solo "/"), senza schema, host, "//",
     * backslash, "..", caratteri di controllo o spazi; /login, /signup e /sso/... diventano "/". Altrimenti "/".
     */
    public static String safeFrom(String from) {
        if (from == null || from.isEmpty() || from.length() > MAX_FROM || !from.startsWith("/")) {
            return DEFAULT_FROM;
        }
        if (from.contains("//") || from.contains("\\") || from.contains("..")) {
            return DEFAULT_FROM;
        }
        String lower = from.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("%2e") || lower.contains("%2f") || lower.contains("%5c")) {
            return DEFAULT_FROM;
        }
        for (int i = 0; i < from.length(); i++) {
            char c = from.charAt(i);
            if (c <= 0x20 || c == 0x7f) {
                return DEFAULT_FROM;
            }
        }
        String path = lower.split("[?#]", 2)[0];
        if (path.equals("/login") || path.startsWith("/login/") || path.equals("/signup") || path.startsWith("/signup/")
                || path.equals("/sso") || path.startsWith("/sso/")) {
            return DEFAULT_FROM;
        }
        return from;
    }

    private String fail(Client client, SsoException e) {
        ErrorLog.logger.warn("Accesso con Account Axiom non riuscito ({}): {}", e.code(), e.getMessage());
        return errorRedirect(client, e.code());
    }

    String errorRedirect(Client client, String code) {
        return client == Client.APP
                ? config.appReturnUrl() + "?error=" + enc(code)
                : config.webBase() + "/login?sso_error=" + enc(code);
    }

    private static ResponseCookie stateCookie(String value, boolean secure, long maxAgeSeconds) {
        return ResponseCookie.from(STATE_COOKIE, value)
                .httpOnly(true)
                .secure(secure)
                .sameSite("Lax")
                .path(COOKIE_PATH)
                .maxAge(maxAgeSeconds)
                .build();
    }

    private static String readCookie(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie c : cookies) {
            if (name.equals(c.getName()) && c.getValue() != null && !c.getValue().isEmpty()) {
                return c.getValue();
            }
        }
        return null;
    }

    static String pkceChallenge(String verifier) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        return a != null && b != null
                && MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
