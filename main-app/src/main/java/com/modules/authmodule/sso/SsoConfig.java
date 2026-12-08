package com.modules.authmodule.sso;

import com.modules.common.logs.errorlog.ErrorLog;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Locale;

/**
 * Configurazione dell'accesso con "Account Axiom" (Keycloak, realm axiom, client {@code digitalmenu}). Le property
 * {@code app.sso.*} hanno come default le variabili d'ambiente {@code AXIOM_SSO_*} (LegacyPropertiesEnvironmentPostProcessor
 * in common; vedi docs/SSO.md). L'SSO è attivo solo con {@code app.sso.enabled=true} e issuer, client id, secret e
 * redirect URI impostati; un issuer in http verso un host non locale è rifiutato (salvo
 * {@code app.sso.allow-insecure-http}, solo sviluppo). Il secret non viene mai scritto nei log.
 */
@Component
public class SsoConfig {
    public static final String CALLBACK_PATH = "/api/auth/public/sso/callback";
    public static final String DEFAULT_APP_RETURN_URL = "dineupsala://sso";

    @Value("${app.sso.enabled:false}")
    private boolean enabledFlag;
    @Value("${app.sso.issuer:}")
    private String issuer;
    @Value("${app.sso.client-id:digitalmenu}")
    private String clientId;
    @Value("${app.sso.client-secret:}")
    private String clientSecret;
    /** Ritorno del login registrato sul client Keycloak: {@code <API pubblica>/api/auth/public/sso/callback}. */
    @Value("${app.sso.redirect-uri:}")
    private String redirectUri;
    /** Solo sviluppo: ammette un issuer http non locale (es. http://keycloak:8080 nella rete di docker compose). */
    @Value("${app.sso.allow-insecure-http:false}")
    private boolean allowInsecureHttp;
    /** Sito (web) a cui tornare dopo l'accesso. Vuoto = {@code client.url}. */
    @Value("${app.sso.web-url:}")
    private String webUrl;
    @Value("${client.url:http://localhost:3000}")
    private String clientUrl;
    /** Indirizzo di ritorno dell'app DineUp Sala (browser di sistema → app). */
    @Value("${app.sso.app-return-url:" + DEFAULT_APP_RETURN_URL + "}")
    private String appReturnUrl;

    private boolean enabled;

    public SsoConfig() {
    }

    /** Per i test. */
    public SsoConfig(boolean enabledFlag, String issuer, String clientId, String clientSecret, String redirectUri,
                     String webUrl, boolean allowInsecureHttp) {
        this.enabledFlag = enabledFlag;
        this.issuer = issuer;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.redirectUri = redirectUri;
        this.webUrl = webUrl;
        this.clientUrl = "http://localhost:3000";
        this.allowInsecureHttp = allowInsecureHttp;
        this.appReturnUrl = DEFAULT_APP_RETURN_URL;
        init();
    }

    @PostConstruct
    void init() {
        issuer = trimToNull(issuer);
        if (issuer != null) {
            issuer = issuer.replaceAll("/+$", "");
        }
        clientId = trimToNull(clientId);
        clientSecret = trimToNull(clientSecret);
        redirectUri = trimToNull(redirectUri);
        String web = trimToNull(webUrl);
        if (web == null) {
            web = trimToNull(clientUrl);
        }
        webUrl = web == null ? "" : web.replaceAll("/+$", "");
        appReturnUrl = trimToNull(appReturnUrl) == null ? DEFAULT_APP_RETURN_URL : appReturnUrl.trim();

        enabled = enabledFlag && issuer != null && clientId != null && clientSecret != null && redirectUri != null;
        if (enabledFlag && !enabled) {
            ErrorLog.logger.error("AXIOM_SSO_ENABLED=true ma mancano AXIOM_SSO_ISSUER, AXIOM_SSO_CLIENT_ID, "
                    + "AXIOM_SSO_CLIENT_SECRET o AXIOM_SSO_REDIRECT_URI: accesso con Account Axiom disattivato.");
        }
        if (enabled && !allowInsecureHttp && plainHttpToRemoteHost(issuer)) {
            ErrorLog.logger.error("AXIOM_SSO_ISSUER usa http verso un host non locale: accesso con Account Axiom disattivato. Usa https.");
            enabled = false;
        }
        if (enabled && webUrl.isEmpty()) {
            ErrorLog.logger.error("Manca l'indirizzo del sito (AXIOM_SSO_WEB_URL o client.url): accesso con Account Axiom disattivato.");
            enabled = false;
        }
        if (enabled) {
            ErrorLog.logger.info("Accesso con Account Axiom attivo (issuer {}, client {}, ritorno {}, sito {})",
                    issuer, clientId, redirectUri, webUrl);
        }
    }

    /** True se l'SSO è attivo e configurato (non verifica la raggiungibilità del provider). */
    public boolean enabled() {
        return enabled;
    }

    public String issuer() {
        return issuer;
    }

    public String clientId() {
        return clientId;
    }

    public String clientSecret() {
        return clientSecret;
    }

    public boolean allowInsecureHttp() {
        return allowInsecureHttp;
    }

    public String redirectUri() {
        return redirectUri;
    }

    /** Sito senza "/" finale: dopo l'accesso si torna su {@code webBase() + /sso/callback} o {@code /login}. */
    public String webBase() {
        return webUrl;
    }

    public String appReturnUrl() {
        return appReturnUrl;
    }

    /** http (senza TLS) verso un host diverso da localhost/loopback. */
    static boolean plainHttpToRemoteHost(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(url.trim());
            String host = uri.getHost();
            if (!"http".equalsIgnoreCase(uri.getScheme()) || host == null) {
                return false;
            }
            String h = host.toLowerCase(Locale.ROOT);
            return !(h.equals("localhost") || h.endsWith(".localhost") || h.startsWith("127.") || h.equals("[::1]")
                    || h.equals("::1"));
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    private static String trimToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
