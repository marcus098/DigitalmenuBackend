package com.modules.common.siteaccess;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;

/**
 * Token di accesso al sito di un locale protetto da password (anteprima riservata).
 * <p>
 * Formato: {@code sa1.<idAgency>.<scadenza in secondi epoch>.<firma>}, con firma HMAC-SHA256 in base64url.
 * La chiave è derivata dal segreto dei JWT ({@code jwt.application.key}, uguale in main-app e webflux) con
 * un'etichetta dedicata, quindi la firma non è riutilizzabile come JWT e viceversa. Non è un JWT: non autentica
 * nessun utente e vale solo per vedere il sito (e ordinare) del locale indicato, fino alla scadenza.
 */
public final class SiteAccessToken {

    /** Header con cui il client invia il token. */
    public static final String HEADER = "X-Site-Access";
    /** Codice della risposta 401 quando il sito è protetto e manca un token valido. */
    public static final String LOCKED_CODE = "SITE_LOCKED";
    /** Durata del token dopo lo sblocco. */
    public static final Duration VALIDITY = Duration.ofHours(12);

    private static final String PREFIX = "sa1";
    private static final String KEY_LABEL = "dineup-site-access-v1";
    private static final String HMAC = "HmacSHA256";

    private final byte[] key;

    /** @param secret segreto del server (jwt.application.key): mai salvato né restituito così com'è. */
    public SiteAccessToken(String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("Segreto per i token di accesso al sito mancante");
        }
        this.key = hmac(secret.getBytes(StandardCharsets.UTF_8), KEY_LABEL);
    }

    /** Token per il locale {@code idAgency} valido fino a {@code expiresAt}. */
    public String issue(long idAgency, Instant expiresAt) {
        String payload = PREFIX + "." + idAgency + "." + expiresAt.getEpochSecond();
        return payload + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(hmac(key, payload));
    }

    /** True se il token è integro, del locale {@code idAgency} e non ancora scaduto a {@code now}. */
    public boolean isValid(String token, long idAgency, Instant now) {
        if (token == null || token.length() > 200) return false;
        String[] parts = token.strip().split("\\.");
        if (parts.length != 4 || !PREFIX.equals(parts[0])) return false;
        long tokenAgency;
        long expires;
        byte[] signature;
        try {
            tokenAgency = Long.parseLong(parts[1]);
            expires = Long.parseLong(parts[2]);
            signature = Base64.getUrlDecoder().decode(parts[3]);
        } catch (IllegalArgumentException e) {
            return false;
        }
        byte[] expected = hmac(key, parts[0] + "." + parts[1] + "." + parts[2]);
        // confronto a tempo costante prima di guardare il resto
        if (!MessageDigest.isEqual(expected, signature)) return false;
        return tokenAgency == idAgency && now.getEpochSecond() < expires;
    }

    private static byte[] hmac(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(key, HMAC));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 non disponibile", e);
        }
    }
}
