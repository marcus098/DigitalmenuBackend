package com.modules.authmodule.sso;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/** Codici monouso (60 s, una volta, salvati come hash), state dei login (5 min, una volta) e pagina di ritorno sicura. */
class SsoStoresTest {

    static class MutableClock extends Clock {
        Instant now = Instant.parse("2026-12-01T10:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private static final SsoCodeStore.Grant GRANT = new SsoCodeStore.Grant(1, 5, "sid-1");

    @Test
    void codeIsSingleUse() {
        SsoCodeStore store = new SsoCodeStore(new MutableClock());
        String code = store.issue(GRANT);
        assertThat(Base64.getUrlDecoder().decode(code).length).isGreaterThanOrEqualTo(32);
        assertThat(store.consume(code)).isEqualTo(GRANT);
        assertThat(store.consume(code)).isNull();
    }

    @Test
    void codeExpiresAfterSixtySeconds() {
        MutableClock clock = new MutableClock();
        SsoCodeStore store = new SsoCodeStore(clock);
        String fresh = store.issue(GRANT);
        String old = store.issue(GRANT);
        clock.now = clock.now.plus(Duration.ofSeconds(59));
        assertThat(store.consume(fresh)).isEqualTo(GRANT);
        clock.now = clock.now.plus(Duration.ofSeconds(2));
        assertThat(store.consume(old)).isNull();
    }

    @Test
    void unknownOrBlankCodes() {
        SsoCodeStore store = new SsoCodeStore(new MutableClock());
        store.issue(GRANT);
        assertThat(store.consume(null)).isNull();
        assertThat(store.consume("")).isNull();
        assertThat(store.consume("non-esiste")).isNull();
        assertThat(store.consume("x".repeat(500))).isNull();
    }

    @Test
    void stateIsSingleUseAndExpires() {
        MutableClock clock = new MutableClock();
        SsoStateStore store = new SsoStateStore(clock);
        store.put("s1", "verifier", "nonce", "/dashboard", SsoService.Client.APP, true);
        store.put("s2", "verifier", "nonce", "/", SsoService.Client.WEB, false);
        SsoStateStore.PendingLogin p = store.consume("s1");
        assertThat(p.codeVerifier()).isEqualTo("verifier");
        assertThat(p.from()).isEqualTo("/dashboard");
        assertThat(p.client()).isEqualTo(SsoService.Client.APP);
        assertThat(p.silent()).isTrue();
        assertThat(store.consume("s1")).isNull();
        clock.now = clock.now.plus(Duration.ofMinutes(5)).plusSeconds(1);
        assertThat(store.consume("s2")).isNull();
        assertThat(store.consume(null)).isNull();
    }

    @Test
    void safeFrom() {
        assertThat(SsoService.safeFrom("/")).isEqualTo("/");
        assertThat(SsoService.safeFrom("/dashboard")).isEqualTo("/dashboard");
        assertThat(SsoService.safeFrom("/pizzeria/sala?tavolo=3#x")).isEqualTo("/pizzeria/sala?tavolo=3#x");
        for (String bad : new String[]{null, "", "https://evil.it/dashboard", "//evil.it/dashboard", "/\\evil.it",
                "/a//evil.it", "/a/../b", "/a/%2e%2e/b", "/a/%2F%2Fevil.it", "/a%5Cb", "/a b", "/a\nb", "dashboard",
                "javascript:alert(1)", "/login", "/login?from=/x", "/LOGIN", "/signup", "/sso/callback?code=x",
                "/" + "x".repeat(600)}) {
            assertThat(SsoService.safeFrom(bad)).as(String.valueOf(bad)).isEqualTo("/");
        }
    }

    @Test
    void clientParam() {
        assertThat(SsoService.Client.parse("app")).isEqualTo(SsoService.Client.APP);
        assertThat(SsoService.Client.parse("APP")).isEqualTo(SsoService.Client.APP);
        assertThat(SsoService.Client.parse("web")).isEqualTo(SsoService.Client.WEB);
        assertThat(SsoService.Client.parse("altro")).isEqualTo(SsoService.Client.WEB);
        assertThat(SsoService.Client.parse(null)).isEqualTo(SsoService.Client.WEB);
    }

    @Test
    void pkceChallengeIsS256() {
        // Esempio dell'RFC 7636 (appendice B)
        assertThat(SsoService.pkceChallenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
                .isEqualTo("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM");
    }
}
