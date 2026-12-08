package com.modules.authmodule.sso;

import com.axiomgroup.auth.sso.AxiomOidcClient;
import com.axiomgroup.auth.sso.AxiomOidcException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

import java.time.Clock;

/**
 * Facade su {@link AxiomOidcClient} (axiom-auth-starter) configurato da {@link SsoConfig}: discovery, URL di
 * autorizzazione, scambio del codice e validazione di ID/access/logout token con le chiavi JWKS di Keycloak.
 * Converte le {@link AxiomOidcException} in {@link SsoException}.
 */
@Component
public class OidcProvider {

    /** Risposta del token endpoint: solo i due token che servono. */
    public record Tokens(String idToken, String accessToken) {
    }

    private final SsoConfig config;
    private final AxiomOidcClient client;

    @Autowired
    public OidcProvider(SsoConfig config) {
        this(config, Clock.systemUTC());
    }

    OidcProvider(SsoConfig config, Clock clock) {
        this.config = config;
        this.client = new AxiomOidcClient(
                config.issuer(), config.clientId(), config.clientSecret(), config.allowInsecureHttp(), clock);
    }

    /** Endpoint del provider (discovery, in cache); verifica anche che l'issuer pubblicato sia quello configurato. */
    public AxiomOidcClient.Metadata metadata() {
        try {
            return client.metadata();
        } catch (AxiomOidcException e) {
            throw new SsoException(SsoException.FAILED, e.getMessage(), e);
        }
    }

    public String authorizationUrl(String state, String nonce, String codeChallenge, boolean silent) {
        try {
            return client.authorizationUrl(config.redirectUri(), state, nonce, codeChallenge, silent, AxiomOidcClient.DEFAULT_SCOPE);
        } catch (AxiomOidcException e) {
            throw new SsoException(SsoException.FAILED, e.getMessage(), e);
        }
    }

    /** URL di end_session del provider (ritorno su /login del sito), o null se non disponibile. */
    public String endSessionUrl(String idTokenHint) {
        return client.endSessionUrl(config.webBase() + "/login", idTokenHint);
    }

    public Tokens exchangeCode(String code, String codeVerifier) {
        try {
            AxiomOidcClient.Tokens t = client.exchangeCode(code, codeVerifier, config.redirectUri());
            return new Tokens(t.idToken(), t.accessToken());
        } catch (AxiomOidcException e) {
            throw new SsoException(SsoException.FAILED, e.getMessage(), e);
        }
    }

    public Jwt validateIdToken(String idToken, String expectedNonce) {
        try {
            return client.validateIdToken(idToken, expectedNonce);
        } catch (AxiomOidcException e) {
            throw new SsoException(SsoException.FAILED, e.getMessage(), e);
        }
    }

    public Jwt validateAccessToken(String accessToken) {
        try {
            return client.validateAccessToken(accessToken);
        } catch (AxiomOidcException e) {
            throw new SsoException(SsoException.FAILED, e.getMessage(), e);
        }
    }

    public Jwt validateLogoutToken(String logoutToken) {
        try {
            return client.validateLogoutToken(logoutToken);
        } catch (AxiomOidcException e) {
            throw new SsoException(SsoException.FAILED, e.getMessage(), e);
        }
    }
}
