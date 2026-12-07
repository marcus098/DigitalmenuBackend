package com.modules.servletconfiguration.security;

import com.axiomgroup.auth.config.AxiomAuthAutoConfiguration;
import com.modules.common.dto.UserDto;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * I token emessi PRIMA della migrazione (generati con il vecchio JwtService su jjwt 0.12.5, chiave da 64 byte come in
 * produzione) devono restare validi, e quelli nuovi devono avere esattamente lo stesso formato (leggibili dalla
 * versione precedente in caso di rollback e da webflux). Il contesto usa la vera autoconfigurazione di
 * axiom-auth-starter con i default di LegacyPropertiesEnvironmentPostProcessor.
 */
@SpringBootTest(classes = {AxiomAuthAutoConfiguration.class, JwtService.class}, properties = {
        "jwt.application.key=" + LegacyJwtCompatibilityTest.KEY,
        "jwt.application.jwt_expiration=86400000",
        "jwt.application.jwt_expiration_check=26400000"
})
class LegacyJwtCompatibilityTest {

    static final String KEY = "c2VjcmV0LWtleS1kaWdpdGFsbWVudS1jb250cmFjdC10ZXN0LTAxMjM0NTY3ODktYWJjZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXo=";

    /** Vecchio JwtService.builToken: user 42 "pizzeria_da_mario", scadenza tra 100 anni. */
    static final String LEGACY_TOKEN = "eyJhbGciOiJIUzI1NiJ9.eyJpZCI6NDIsImVtYWlsIjoib3duZXJAcGl6emVyaWEuaXQiLCJzdWIiOiJwaXp6ZXJpYV9kYV9tYXJpbyIsImlhdCI6MTc5NjY3OTk4NCwiZXhwIjo0OTUwMjc5OTg0fQ.2PnTswYPplOo-gUh7JiIz0ZJlAcPln-Q7A7GmGdAyLk";
    /** Vecchio token di impersonazione (impBy 1, boss@platform.it). */
    static final String LEGACY_IMP_TOKEN = "eyJhbGciOiJIUzI1NiJ9.eyJpbXBCeSI6MSwiaW1wQnlFbWFpbCI6ImJvc3NAcGxhdGZvcm0uaXQiLCJpZCI6NDIsImltcCI6dHJ1ZSwiZW1haWwiOiJvd25lckBwaXp6ZXJpYS5pdCIsInN1YiI6InBpenplcmlhX2RhX21hcmlvIiwiaWF0IjoxNzk2Njc5OTg0LCJleHAiOjQ5NTAyNzk5ODR9.DXGem6KFMxJO6FngEjBL9mWLyziM8dwCpoGmh58C8uw";
    /** Vecchio token già scaduto. */
    static final String LEGACY_EXPIRED_TOKEN = "eyJhbGciOiJIUzI1NiJ9.eyJpZCI6NDIsImVtYWlsIjoib3duZXJAcGl6emVyaWEuaXQiLCJzdWIiOiJwaXp6ZXJpYV9kYV9tYXJpbyIsImlhdCI6MTc5NjY3OTk4NCwiZXhwIjoxNzk2Njc5OTI0fQ.1p2fnbMVJfXUvHCR8MWJr6AXjFwI5dRLnZGT3P-4XKM";

    @Autowired
    JwtService jwt;

    private static UserDto owner() {
        return SuperadminTestSupport.user(42, "pizzeria_da_mario", "owner@pizzeria.it", "ROLE_ADMIN", 7);
    }

    @Test
    void legacyTokenIsStillValid() {
        assertEquals("pizzeria_da_mario", jwt.extractUsername(LEGACY_TOKEN));
        assertEquals("owner@pizzeria.it", jwt.extractEmail(LEGACY_TOKEN));
        assertEquals(42L, jwt.extractUserID(LEGACY_TOKEN));
        assertTrue(jwt.isTokenValid(LEGACY_TOKEN, owner()));
        assertFalse(jwt.isTokenValid(LEGACY_TOKEN, SuperadminTestSupport.user(42, "altro", "x@y.it", "ROLE_ADMIN", 7)));
        assertFalse(JwtService.isImpersonation(jwt.extractAll(LEGACY_TOKEN)));
        assertFalse(jwt.isTokenExpiringSoon(LEGACY_TOKEN));
    }

    @Test
    void legacyImpersonationTokenIsStillRecognised() {
        Claims c = jwt.extractAll(LEGACY_IMP_TOKEN);
        assertTrue(JwtService.isImpersonation(c));
        assertEquals(1L, JwtService.impersonatedBy(c));
        assertEquals("boss@platform.it", JwtService.impersonatedByEmail(c));
        assertTrue(jwt.isTokenValid(LEGACY_IMP_TOKEN, owner()));
    }

    @Test
    void legacyExpiredTokenIsRejectedAsBefore() {
        assertThrows(ExpiredJwtException.class, () -> jwt.extractAll(LEGACY_EXPIRED_TOKEN));
        assertThrows(ExpiredJwtException.class, () -> jwt.isTokenValid(LEGACY_EXPIRED_TOKEN, owner()));
    }

    @Test
    void newTokensHaveTheLegacyFormat() {
        String token = jwt.generateToken(owner());

        String header = new String(Base64.getUrlDecoder().decode(token.split("\\.")[0]), StandardCharsets.UTF_8);
        assertEquals("{\"alg\":\"HS256\"}", header, "HS256 anche con la chiave da 64 byte, come prima");

        // verificabile con jjwt "nudo" e la stessa chiave = come la verificava la versione precedente (rollback)
        Claims c = Jwts.parser().verifyWith(Keys.hmacShaKeyFor(Decoders.BASE64.decode(KEY))).build()
                .parseSignedClaims(token).getPayload();
        assertEquals(Set.of("email", "id", "sub", "iat", "exp"), c.keySet(), "nessun claim roles/role/tv in più");
        assertEquals("pizzeria_da_mario", c.getSubject());
        assertEquals(42, ((Number) c.get("id")).intValue());
        long ttl = c.getExpiration().getTime() - c.getIssuedAt().getTime();
        assertTrue(Math.abs(ttl - 86_400_000L) < 2000, "durata jwt.application.jwt_expiration");

        assertTrue(jwt.isTokenValid(token, owner()));
        assertEquals(42L, jwt.extractUserID(token));
    }

    @Test
    void newImpersonationTokensHaveTheLegacyFormat() {
        String token = jwt.generateImpersonationToken(owner(), 1L, "boss@platform.it");
        Claims c = jwt.extractAll(token);
        assertEquals(Set.of("email", "id", "sub", "iat", "exp", "imp", "impBy", "impByEmail"), c.keySet());
        assertTrue(JwtService.isImpersonation(c));
        assertEquals(1L, JwtService.impersonatedBy(c));
        long ttl = c.getExpiration().getTime() - c.getIssuedAt().getTime();
        assertTrue(Math.abs(ttl - JwtService.IMPERSONATION_EXPIRATION_MS) < 2000);
    }
}
