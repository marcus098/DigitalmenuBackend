package com.modules.authmodule.sso;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifica dei token con la JWKS di un provider finto (server HTTP locale): logout token secondo l'OIDC Back-Channel
 * Logout, ID token con nonce/aud/iss, discovery, URL di login/logout e regole di configurazione.
 */
class OidcProviderTest {
    private static final String CALLBACK = "https://dineup.axiomgroup.it/api/auth/public/sso/callback";
    private static final String WEB = "https://dineup.axiomgroup.it";

    private static FakeOidcProvider fake;
    private static OidcProvider provider;

    @BeforeAll
    static void start() {
        fake = new FakeOidcProvider();
        provider = new OidcProvider(config(fake.issuer(), WEB + "/"));
    }

    @AfterAll
    static void stop() {
        fake.close();
    }

    private static SsoConfig config(String issuer, String web) {
        return new SsoConfig(true, issuer, FakeOidcProvider.CLIENT_ID, FakeOidcProvider.CLIENT_SECRET, CALLBACK, web, false);
    }

    private static String logoutToken(Consumer<Map<String, Object>> change) {
        Map<String, Object> claims = new LinkedHashMap<>(fake.logoutClaims("sub-1", "sid-1"));
        change.accept(claims);
        return fake.sign(claims);
    }

    private static void assertRejected(String token) {
        assertThatThrownBy(() -> provider.validateLogoutToken(token)).isInstanceOf(SsoException.class);
    }

    @Test
    void validLogoutToken() {
        Jwt jwt = provider.validateLogoutToken(logoutToken(c -> {
        }));
        assertThat(jwt.getClaimAsString("sid")).isEqualTo("sid-1");
        assertThat(jwt.getSubject()).isEqualTo("sub-1");
        provider.validateLogoutToken(logoutToken(c -> c.remove("sub")));
        provider.validateLogoutToken(logoutToken(c -> c.remove("sid")));
        Map<String, Object> claims = new LinkedHashMap<>(fake.logoutClaims("sub-1", "sid-1"));
        claims.remove("exp");
        provider.validateLogoutToken(FakeOidcProvider.sign(claims, fake.key(), new JOSEObjectType("logout+jwt")));
    }

    @Test
    void logoutTokenRules() {
        assertRejected(logoutToken(c -> c.put("aud", List.of("altro-client"))));
        assertRejected(logoutToken(c -> c.put("iss", "https://evil.example/realms/axiom")));
        assertRejected(logoutToken(c -> c.remove("events")));
        assertRejected(logoutToken(c -> c.put("events", Map.of("http://example.com/other", Map.of()))));
        assertRejected(logoutToken(c -> c.put("nonce", "n")));
        assertRejected(logoutToken(c -> {
            c.remove("sid");
            c.remove("sub");
        }));
        assertRejected(logoutToken(c -> c.put("iat", Instant.now().minusSeconds(3600))));
        assertRejected(logoutToken(c -> c.put("iat", Instant.now().plusSeconds(3600))));
        assertRejected(logoutToken(c -> c.remove("iat")));
        assertRejected(logoutToken(c -> c.put("exp", Instant.now().minusSeconds(600))));
        assertRejected("non-un-jwt");
    }

    @Test
    void logoutTokenSignedWithUnknownKeyIsRejected() throws Exception {
        RSAKey other = new RSAKeyGenerator(2048).keyID("test-key").generate();
        assertRejected(FakeOidcProvider.sign(fake.logoutClaims("sub-1", "sid-1"), other, JOSEObjectType.JWT));
    }

    @Test
    void idTokenRules() {
        Map<String, Object> ok = fake.idClaims("sub-1", "a@b.it", true, "nonce-1", "sid-1");
        assertThat(provider.validateIdToken(fake.sign(ok), "nonce-1").getSubject()).isEqualTo("sub-1");

        assertThatThrownBy(() -> provider.validateIdToken(fake.sign(ok), "altro-nonce")).isInstanceOf(SsoException.class);
        Map<String, Object> wrongAud = new LinkedHashMap<>(ok);
        wrongAud.put("aud", List.of("altro"));
        wrongAud.put("azp", "altro");
        assertThatThrownBy(() -> provider.validateIdToken(fake.sign(wrongAud), "nonce-1")).isInstanceOf(SsoException.class);
        Map<String, Object> expired = new LinkedHashMap<>(ok);
        expired.put("exp", Instant.now().minusSeconds(600));
        assertThatThrownBy(() -> provider.validateIdToken(fake.sign(expired), "nonce-1")).isInstanceOf(SsoException.class);
    }

    @Test
    void authorizationAndLogoutUrls() {
        String url = provider.authorizationUrl("st", "no", "ch", true);
        URI uri = URI.create(url);
        assertThat(uri.getPath()).isEqualTo("/realms/axiom/protocol/openid-connect/auth");
        assertThat(uri.getRawQuery()).contains("response_type=code", "client_id=digitalmenu", "state=st", "nonce=no",
                "code_challenge=ch", "code_challenge_method=S256", "prompt=none",
                "redirect_uri=https%3A%2F%2Fdineup.axiomgroup.it%2Fapi%2Fauth%2Fpublic%2Fsso%2Fcallback");
        assertThat(provider.authorizationUrl("st", "no", "ch", false)).doesNotContain("prompt=");

        String logout = provider.endSessionUrl("id.token.hint");
        assertThat(logout).startsWith(fake.issuer() + "/protocol/openid-connect/logout?")
                .contains("client_id=digitalmenu", "id_token_hint=id.token.hint",
                        "post_logout_redirect_uri=https%3A%2F%2Fdineup.axiomgroup.it%2Flogin");
    }

    @Test
    void discoveryIsCachedAndIssuerChecked() {
        int before = fake.discoveryCalls.get();
        provider.metadata();
        provider.metadata();
        assertThat(fake.discoveryCalls.get() - before).isLessThanOrEqualTo(1);
        assertThatThrownBy(() -> new OidcProvider(config(fake.base() + "/realms/altro", WEB)).metadata())
                .isInstanceOf(SsoException.class);
    }

    @Test
    void configRules() {
        String https = "https://account.axiomgroup.it/realms/axiom";
        assertThat(new SsoConfig(true, https, "digitalmenu", "s", CALLBACK, WEB, false).enabled()).isTrue();
        assertThat(new SsoConfig(true, "http://localhost:8180/realms/axiom", "c", "s", CALLBACK, WEB, false).enabled()).isTrue();
        // http verso host remoto: rifiutato, salvo allow-insecure-http (solo sviluppo)
        assertThat(new SsoConfig(true, "http://keycloak:8080/realms/axiom", "c", "s", CALLBACK, WEB, false).enabled()).isFalse();
        assertThat(new SsoConfig(true, "http://keycloak:8080/realms/axiom", "c", "s", CALLBACK, WEB, true).enabled()).isTrue();
        // spento o incompleto
        assertThat(new SsoConfig(false, https, "c", "s", CALLBACK, WEB, false).enabled()).isFalse();
        assertThat(new SsoConfig(true, https, "c", "", CALLBACK, WEB, false).enabled()).isFalse();
        assertThat(new SsoConfig(true, "", "c", "s", CALLBACK, WEB, false).enabled()).isFalse();
        assertThat(new SsoConfig(true, https, "", "s", CALLBACK, WEB, false).enabled()).isFalse();
        assertThat(new SsoConfig(true, https, "c", "s", "", WEB, false).enabled()).isFalse();
        // sito: "/" finale tolto; vuoto = client.url
        assertThat(new SsoConfig(true, https + "/", "c", "s", CALLBACK, WEB + "//", false).webBase()).isEqualTo(WEB);
        assertThat(new SsoConfig(true, https + "/", "c", "s", CALLBACK, WEB, false).issuer()).isEqualTo(https);
        assertThat(new SsoConfig(true, https, "c", "s", CALLBACK, null, false).webBase()).isEqualTo("http://localhost:3000");
        assertThat(new SsoConfig(true, https, "c", "s", CALLBACK, WEB, false).appReturnUrl()).isEqualTo("dineupsala://sso");
    }
}
