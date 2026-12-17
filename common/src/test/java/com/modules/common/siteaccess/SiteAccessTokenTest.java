package com.modules.common.siteaccess;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class SiteAccessTokenTest {

    private static final Instant NOW = Instant.parse("2026-12-17T10:00:00Z");
    private final SiteAccessToken tokens = new SiteAccessToken("segreto-di-prova-abbastanza-lungo");

    @Test
    void tokenValidoPerIlSuoLocale() {
        String token = tokens.issue(42, NOW.plus(SiteAccessToken.VALIDITY));
        assertTrue(tokens.isValid(token, 42, NOW));
        assertTrue(tokens.isValid(token, 42, NOW.plusSeconds(11 * 3600)));
    }

    @Test
    void tokenScadutoNonVale() {
        String token = tokens.issue(42, NOW.plus(SiteAccessToken.VALIDITY));
        assertFalse(tokens.isValid(token, 42, NOW.plus(SiteAccessToken.VALIDITY)));
        assertFalse(tokens.isValid(token, 42, NOW.plusSeconds(13 * 3600)));
    }

    @Test
    void tokenDiUnAltroLocaleNonVale() {
        String token = tokens.issue(42, NOW.plus(SiteAccessToken.VALIDITY));
        assertFalse(tokens.isValid(token, 43, NOW));
    }

    @Test
    void tokenManomessoOFirmatoConAltroSegretoNonVale() {
        String token = tokens.issue(42, NOW.plus(SiteAccessToken.VALIDITY));
        // stesso token con locale o scadenza cambiati: la firma non torna
        String[] p = token.split("\\.");
        assertFalse(tokens.isValid(p[0] + ".43." + p[2] + "." + p[3], 43, NOW));
        assertFalse(tokens.isValid(p[0] + "." + p[1] + "." + (Long.parseLong(p[2]) + 86400) + "." + p[3], 42, NOW));
        assertFalse(new SiteAccessToken("altro-segreto").isValid(token, 42, NOW));
    }

    @Test
    void valoriNonValidiNonLancianoEccezioni() {
        assertFalse(tokens.isValid(null, 42, NOW));
        assertFalse(tokens.isValid("", 42, NOW));
        assertFalse(tokens.isValid("abc", 42, NOW));
        assertFalse(tokens.isValid("sa1.x.y.z", 42, NOW));
        assertFalse(tokens.isValid("sa1.42.1.%%%", 42, NOW));
        assertFalse(tokens.isValid("eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ4In0.c2ln", 42, NOW));
    }

    @Test
    void segretoObbligatorio() {
        assertThrows(IllegalArgumentException.class, () -> new SiteAccessToken(" "));
    }
}
