package com.modules.authmodule.sso;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Provider OIDC finto per i test (imita Keycloak, realm axiom): discovery, JWKS con una chiave RSA generata al volo e
 * token endpoint con client_secret_basic e verifica PKCE S256. Il test registra un codice con {@link #authorize} (come
 * se l'utente avesse fatto login su Keycloak) e i claim dell'ID token / access token che il token endpoint restituirà.
 */
public class FakeOidcProvider implements AutoCloseable {
    public static final String CLIENT_ID = "digitalmenu";
    public static final String CLIENT_SECRET = "test-client-secret";

    /** Login registrato: claim da mettere nei token e PKCE challenge attesa. */
    public record Grant(String nonce, String codeChallenge, Map<String, Object> idClaims, Map<String, Object> accessClaims) {
    }

    private final HttpServer server;
    private final RSAKey key;
    private final Map<String, Grant> grants = new ConcurrentHashMap<>();
    public final AtomicInteger tokenCalls = new AtomicInteger();
    public final AtomicInteger discoveryCalls = new AtomicInteger();

    public FakeOidcProvider() {
        try {
            key = new RSAKeyGenerator(2048).keyID("test-key").generate();
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
    }

    public String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public String issuer() {
        return base() + "/realms/axiom";
    }

    public RSAKey key() {
        return key;
    }

    /** Registra un codice di autorizzazione per il token endpoint. */
    public void authorize(String code, Grant grant) {
        grants.put(code, grant);
    }

    @Override
    public void close() {
        server.stop(0);
    }

    // ------------------------------------------------------------------ firma

    public String sign(Map<String, Object> claims) {
        return sign(claims, key, JOSEObjectType.JWT);
    }

    public static String sign(Map<String, Object> claims, RSAKey signingKey, JOSEObjectType type) {
        try {
            JWTClaimsSet.Builder b = new JWTClaimsSet.Builder();
            claims.forEach((k, v) -> {
                if (v instanceof Instant i) {
                    b.claim(k, Date.from(i));
                } else {
                    b.claim(k, v);
                }
            });
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID()).type(type).build(),
                    b.build());
            jwt.sign(new RSASSASigner(signingKey));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Claim di base di un ID token valido per il client. */
    public Map<String, Object> idClaims(String sub, String email, boolean verified, String nonce, String sid) {
        Map<String, Object> c = new LinkedHashMap<>();
        Instant now = Instant.now();
        c.put("iss", issuer());
        c.put("sub", sub);
        c.put("aud", List.of(CLIENT_ID));
        c.put("azp", CLIENT_ID);
        c.put("iat", now);
        c.put("exp", now.plusSeconds(300));
        c.put("nonce", nonce);
        c.put("sid", sid);
        c.put("email", email);
        c.put("email_verified", verified);
        c.put("name", "Mario Rossi");
        c.put("preferred_username", "mrossi");
        return c;
    }

    /** Claim di un access token di Keycloak con i ruoli del client. */
    public Map<String, Object> accessClaims(String sub, String sid, List<String> roles) {
        Map<String, Object> c = new LinkedHashMap<>();
        Instant now = Instant.now();
        c.put("iss", issuer());
        c.put("sub", sub);
        c.put("aud", List.of("account"));
        c.put("azp", CLIENT_ID);
        c.put("typ", "Bearer");
        c.put("iat", now);
        c.put("exp", now.plusSeconds(300));
        c.put("sid", sid);
        c.put("resource_access", Map.of(CLIENT_ID, Map.of("roles", roles), "account", Map.of("roles", List.of("view-profile"))));
        return c;
    }

    /** Claim di un logout token (OIDC Back-Channel Logout). */
    public Map<String, Object> logoutClaims(String sub, String sid) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("iss", issuer());
        c.put("aud", List.of(CLIENT_ID));
        c.put("iat", Instant.now());
        c.put("exp", Instant.now().plusSeconds(120));
        c.put("jti", "jti-" + System.nanoTime());
        if (sub != null) {
            c.put("sub", sub);
        }
        if (sid != null) {
            c.put("sid", sid);
        }
        c.put("events", Map.of(com.axiomgroup.auth.sso.AxiomOidcTokenValidators.BACKCHANNEL_EVENT, Map.of()));
        return c;
    }

    // ------------------------------------------------------------------ HTTP

    private void handle(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        int status = 200;
        String body;
        if (path.equals("/realms/axiom/.well-known/openid-configuration")) {
            discoveryCalls.incrementAndGet();
            String i = issuer();
            body = "{\"issuer\":\"" + i + "\",\"authorization_endpoint\":\"" + i + "/protocol/openid-connect/auth\","
                    + "\"token_endpoint\":\"" + i + "/protocol/openid-connect/token\","
                    + "\"jwks_uri\":\"" + i + "/protocol/openid-connect/certs\","
                    + "\"end_session_endpoint\":\"" + i + "/protocol/openid-connect/logout\"}";
        } else if (path.equals("/realms/axiom/protocol/openid-connect/certs")) {
            body = new JWKSet(key.toPublicJWK()).toString();
        } else if (path.equals("/realms/axiom/protocol/openid-connect/token") && ex.getRequestMethod().equals("POST")) {
            tokenCalls.incrementAndGet();
            String[] r = token(ex);
            status = Integer.parseInt(r[0]);
            body = r[1];
        } else {
            status = 404;
            body = "{\"error\":\"not_found\"}";
        }
        byte[] out = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, out.length);
        ex.getResponseBody().write(out);
        ex.close();
    }

    private String[] token(HttpExchange ex) throws IOException {
        String expectedBasic = "Basic " + Base64.getEncoder().encodeToString((CLIENT_ID + ":" + CLIENT_SECRET)
                .getBytes(StandardCharsets.UTF_8));
        if (!expectedBasic.equals(ex.getRequestHeaders().getFirst("Authorization"))) {
            return new String[]{"401", "{\"error\":\"unauthorized_client\"}"};
        }
        Map<String, String> form = new LinkedHashMap<>();
        for (String pair : new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).split("&")) {
            String[] kv = pair.split("=", 2);
            form.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8),
                    kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
        }
        Grant grant = grants.remove(form.getOrDefault("code", ""));
        if (grant == null || !"authorization_code".equals(form.get("grant_type"))) {
            return new String[]{"400", "{\"error\":\"invalid_grant\"}"};
        }
        if (!grant.codeChallenge().equals(challenge(form.getOrDefault("code_verifier", "")))) {
            return new String[]{"400", "{\"error\":\"invalid_grant\",\"error_description\":\"PKCE\"}"};
        }
        String id = sign(grant.idClaims());
        String access = grant.accessClaims() == null ? null : sign(grant.accessClaims());
        return new String[]{"200", "{\"token_type\":\"Bearer\",\"id_token\":\"" + id + "\""
                + (access == null ? "" : ",\"access_token\":\"" + access + "\"") + ",\"expires_in\":300}"};
    }

    public static String challenge(String verifier) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(d);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
