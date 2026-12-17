package com.modules.common.siteaccess;

import com.modules.common.siteaccess.SiteAccessRules.Viewer;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class SiteAccessRulesTest {

    private static final Instant NOW = Instant.parse("2026-12-17T10:00:00Z");
    private static final String HASH = "$2a$10$abcdefghijklmnopqrstuuabcdefghijklmnopqrstuvwxyz01234";
    private final SiteAccessToken tokens = new SiteAccessToken("segreto-di-prova");

    @Test
    void sitoSenzaPasswordEPubblico() {
        assertTrue(SiteAccessRules.isAllowed(null, 7, Viewer.ANONYMOUS, null, tokens, NOW));
        assertTrue(SiteAccessRules.isAllowed("", 7, Viewer.ANONYMOUS, null, tokens, NOW));
        assertFalse(SiteAccessRules.isProtected(null));
        assertTrue(SiteAccessRules.isProtected(HASH));
    }

    @Test
    void sitoProtettoSenzaTokenEBloccato() {
        assertFalse(SiteAccessRules.isAllowed(HASH, 7, Viewer.ANONYMOUS, null, tokens, NOW));
        assertFalse(SiteAccessRules.isAllowed(HASH, 7, null, "non-un-token", tokens, NOW));
    }

    @Test
    void tokenValidoSblocca() {
        String token = tokens.issue(7, NOW.plus(SiteAccessToken.VALIDITY));
        assertTrue(SiteAccessRules.isAllowed(HASH, 7, Viewer.ANONYMOUS, token, tokens, NOW));
        // token di un altro locale o scaduto: bloccato
        assertFalse(SiteAccessRules.isAllowed(HASH, 8, Viewer.ANONYMOUS, token, tokens, NOW));
        assertFalse(SiteAccessRules.isAllowed(HASH, 7, Viewer.ANONYMOUS, token, tokens, NOW.plus(SiteAccessToken.VALIDITY)));
    }

    @Test
    void staffDelLocaleESuperadminPassano() {
        assertTrue(SiteAccessRules.isAllowed(HASH, 7, new Viewer(7L, false), null, tokens, NOW));
        assertTrue(SiteAccessRules.isAllowed(HASH, 7, new Viewer(null, true), null, tokens, NOW));
        // staff di un altro locale: serve la password come a tutti
        assertFalse(SiteAccessRules.isAllowed(HASH, 7, new Viewer(8L, false), null, tokens, NOW));
    }

    @Test
    void corpoDellaRispostaHaIlCodice() {
        assertTrue(SiteAccessRules.lockedJson().contains("\"code\":\"SITE_LOCKED\""));
    }
}
