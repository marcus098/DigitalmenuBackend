package com.modules.authmodule.sso;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Codici monouso del passaggio finale dell'SSO: il callback rimanda al sito ({@code /sso/callback?code=…}) o all'app
 * ({@code dineupsala://sso?code=…}) e il client scambia il codice con la risposta di login (POST /exchange), così il
 * JWT non passa mai in un URL. Codice casuale da 32 byte, valido 60 s, usabile una volta, conservato solo come
 * SHA-256. In memoria (una sola istanza di main-app, come lo {@link SsoStateStore}).
 */
@Component
public class SsoCodeStore {
    public static final Duration TTL = Duration.ofSeconds(60);
    static final int MAX_CODES = 10_000;
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Accesso riuscito in attesa dello scambio: utente e sessione SSO già aperta. */
    public record Grant(long userId, long sessionId, String sid) {
    }

    private record Entry(Grant grant, Instant expiresAt) {
    }

    private final Clock clock;
    private final Map<String, Entry> codes = new ConcurrentHashMap<>();

    @Autowired
    public SsoCodeStore() {
        this(Clock.systemUTC());
    }

    SsoCodeStore(Clock clock) {
        this.clock = clock;
    }

    /** Conserva l'accesso e restituisce il codice in chiaro (da mettere solo nel redirect). */
    public String issue(Grant grant) {
        if (codes.size() >= MAX_CODES) {
            cleanup();
            if (codes.size() >= MAX_CODES) {
                throw new SsoException(SsoException.FAILED, "Troppi codici SSO in attesa");
            }
        }
        String code = randomUrlSafe(32);
        codes.put(sha256(code), new Entry(grant, clock.instant().plus(TTL)));
        return code;
    }

    /** L'accesso del codice, una sola volta; null se sconosciuto, già usato o scaduto. */
    public Grant consume(String code) {
        if (code == null || code.isBlank() || code.length() > 200) {
            return null;
        }
        Entry e = codes.remove(sha256(code));
        if (e == null || !e.expiresAt().isAfter(clock.instant())) {
            return null;
        }
        return e.grant();
    }

    @Scheduled(fixedDelay = 60 * 1000)
    public void cleanup() {
        Instant now = clock.instant();
        codes.values().removeIf(e -> !e.expiresAt().isAfter(now));
    }

    static String randomUrlSafe(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
