package com.modules.authmodule.sso;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Login SSO in corso tra /login e /callback, per {@code state}: verificatore PKCE, nonce, pagina di ritorno, client
 * (sito o app) e tentativo silenzioso. Validi 5 minuti e monouso. In memoria: va bene con una sola istanza di main-app;
 * con più istanze servirebbe uno store condiviso o la sessione "sticky". Lo state è anche in un cookie HttpOnly del
 * browser che ha iniziato il login (SsoService): un callback aperto da un altro browser viene rifiutato.
 */
@Component
public class SsoStateStore {
    public static final Duration TTL = Duration.ofMinutes(5);
    /** Tetto contro chi apre /login a raffica: oltre, i nuovi login falliscono finché i vecchi non scadono. */
    static final int MAX_PENDING = 10_000;

    public record PendingLogin(String codeVerifier, String nonce, String from, SsoService.Client client, boolean silent,
                               Instant createdAt) {
    }

    private final Clock clock;
    private final Map<String, PendingLogin> pending = new ConcurrentHashMap<>();

    @Autowired
    public SsoStateStore() {
        this(Clock.systemUTC());
    }

    SsoStateStore(Clock clock) {
        this.clock = clock;
    }

    public void put(String state, String codeVerifier, String nonce, String from, SsoService.Client client, boolean silent) {
        if (pending.size() >= MAX_PENDING) {
            cleanup();
            if (pending.size() >= MAX_PENDING) {
                throw new SsoException(SsoException.FAILED, "Troppi login SSO in corso");
            }
        }
        pending.put(state, new PendingLogin(codeVerifier, nonce, from, client, silent, clock.instant()));
    }

    /** Restituisce e rimuove il login in corso (una sola volta); null se sconosciuto o scaduto. */
    public PendingLogin consume(String state) {
        if (state == null) {
            return null;
        }
        PendingLogin p = pending.remove(state);
        if (p == null || p.createdAt().plus(TTL).isBefore(clock.instant())) {
            return null;
        }
        return p;
    }

    @Scheduled(fixedDelay = 5 * 60 * 1000)
    public void cleanup() {
        Instant limit = clock.instant().minus(TTL);
        pending.values().removeIf(p -> p.createdAt().isBefore(limit));
    }
}
