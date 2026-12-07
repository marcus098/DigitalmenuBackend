package com.modules.webfluxmodule.services;

import com.axiomgroup.auth.config.AxiomAuthAutoConfiguration;
import com.modules.webfluxmodule.models.db.Users;
import io.jsonwebtoken.ExpiredJwtException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.junit.jupiter.api.Assertions.*;

/**
 * webflux (SSE) deve accettare i token emessi da main-app prima della migrazione: stessi token del test omonimo di
 * main-app, generati con il vecchio JwtService (jjwt 0.12.5, chiave da 64 byte).
 */
@SpringBootTest(classes = {AxiomAuthAutoConfiguration.class, JwtService.class}, properties = {
        "jwt.application.key=c2VjcmV0LWtleS1kaWdpdGFsbWVudS1jb250cmFjdC10ZXN0LTAxMjM0NTY3ODktYWJjZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXo=",
        "jwt.application.jwt_expiration=86400000",
        "jwt.application.jwt_expiration_check=26400000"
})
class LegacyJwtCompatibilityTest {

    static final String LEGACY_TOKEN = "eyJhbGciOiJIUzI1NiJ9.eyJpZCI6NDIsImVtYWlsIjoib3duZXJAcGl6emVyaWEuaXQiLCJzdWIiOiJwaXp6ZXJpYV9kYV9tYXJpbyIsImlhdCI6MTc5NjY3OTk4NCwiZXhwIjo0OTUwMjc5OTg0fQ.2PnTswYPplOo-gUh7JiIz0ZJlAcPln-Q7A7GmGdAyLk";
    static final String LEGACY_EXPIRED_TOKEN = "eyJhbGciOiJIUzI1NiJ9.eyJpZCI6NDIsImVtYWlsIjoib3duZXJAcGl6emVyaWEuaXQiLCJzdWIiOiJwaXp6ZXJpYV9kYV9tYXJpbyIsImlhdCI6MTc5NjY3OTk4NCwiZXhwIjoxNzk2Njc5OTI0fQ.1p2fnbMVJfXUvHCR8MWJr6AXjFwI5dRLnZGT3P-4XKM";

    @Autowired
    JwtService jwt;

    @Test
    void legacyTokenIsAccepted() {
        assertEquals("pizzeria_da_mario", jwt.extractUsername(LEGACY_TOKEN));
        assertEquals("owner@pizzeria.it", jwt.extractEmail(LEGACY_TOKEN));
        assertEquals(42L, jwt.extractUserID(LEGACY_TOKEN));
        assertFalse(jwt.isExpired(LEGACY_TOKEN));
        Users user = new Users();
        user.setUsername("pizzeria_da_mario");
        assertTrue(jwt.isTokenValid(LEGACY_TOKEN, user));
        user.setUsername("altro");
        assertFalse(jwt.isTokenValid(LEGACY_TOKEN, user));
    }

    @Test
    void expiredTokenRejectedAsBefore() {
        assertThrows(ExpiredJwtException.class, () -> jwt.isExpired(LEGACY_EXPIRED_TOKEN));
    }
}
