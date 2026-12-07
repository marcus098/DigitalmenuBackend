package com.modules.mainapp.payment.crypto;

import com.axiomgroup.security.config.AxiomSecurityProperties;
import com.axiomgroup.security.crypto.AxiomFieldEncryptor;
import com.modules.common.logs.errorlog.ErrorLog;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.Base64;

/**
 * Cifratura dei segreti dei locali (chiavi API Stripe/SumUp, webhook secret) con AES-256-GCM.
 * <p>
 * Formato salvato a DB: {@code v1:} + base64(iv[12] || ciphertext || tag[16]). IV casuale per ogni cifratura.
 * Chiave: proprietà {@code app.secrets.encryption-key} (env {@code APP_SECRETS_ENCRYPTION_KEY}), base64 di 32 byte.
 * <p>
 * La cifratura vera e propria è di {@link AxiomFieldEncryptor} (axiom-security-starter), che usa lo stesso algoritmo e
 * lo stesso layout iv||ciphertext||tag senza dati associati: cambia solo il prefisso ({@code axenc:v1:<keyId>:}).
 * Questa classe traduce i prefissi nei due sensi, quindi i valori già salvati si leggono senza migrazione del DB e i
 * valori nuovi restano nel formato {@code v1:} (leggibili anche dalla versione precedente, in caso di rollback).
 * Non si usa il bean dello starter ({@code axiom.security.encryption.key}): con una chiave non valida farebbe fallire
 * l'avvio, mentre qui l'applicazione deve partire comunque.
 * <p>
 * L'applicazione parte anche senza chiave (errore nel log): in quel caso {@link #isAvailable()} è false, i segreti
 * non si possono salvare (503) né leggere e i pagamenti online risultano disattivati.
 */
@Component
public class SecretCipher {

    public static final String PREFIX = "v1:";
    public static final String NOT_CONFIGURED = "Cifratura non configurata sul server";

    /** Id della chiave nel formato di AxiomFieldEncryptor: una sola chiave, mai scritto a DB. */
    private static final String KEY_ID = "v1";
    private static final String AXIOM_PREFIX = AxiomFieldEncryptor.PREFIX + KEY_ID + ":";
    private static final int IV_BYTES = 12;
    private static final int TAG_BYTES = 16;

    private final AxiomFieldEncryptor encryptor;
    private final String configError;

    public SecretCipher(@Value("${app.secrets.encryption-key:}") String base64Key) {
        AxiomFieldEncryptor enc = null;
        String err = null;
        if (base64Key == null || base64Key.isBlank() || base64Key.contains("REPLACE")) {
            err = "app.secrets.encryption-key (APP_SECRETS_ENCRYPTION_KEY) non impostata";
        } else {
            try {
                byte[] raw = Base64.getDecoder().decode(base64Key.trim());
                if (raw.length != 32) {
                    err = "app.secrets.encryption-key deve essere il base64 di 32 byte (trovati " + raw.length + ")";
                } else {
                    AxiomSecurityProperties.Encryption cfg = new AxiomSecurityProperties.Encryption();
                    cfg.setKey(base64Key.trim());
                    cfg.setKeyId(KEY_ID);
                    enc = new AxiomFieldEncryptor(cfg);
                }
            } catch (IllegalArgumentException e) {
                err = "app.secrets.encryption-key non è base64 valido";
            }
        }
        this.encryptor = enc;
        this.configError = err;
    }

    @PostConstruct
    void logStatus() {
        if (configError != null) {
            ErrorLog.logger.error("!!! SEGRETI: {}. I locali non potranno salvare le chiavi di pagamento e i "
                    + "pagamenti online sono DISATTIVATI. Genera la chiave con: openssl rand -base64 32 !!!", configError);
        }
    }

    public boolean isAvailable() {
        return encryptor != null;
    }

    /** @throws ResponseStatusException 503 se la chiave di cifratura non è configurata */
    public void requireAvailable() {
        if (!isAvailable()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, NOT_CONFIGURED);
        }
    }

    public String encrypt(String plaintext) {
        if (plaintext == null) return null;
        requireAvailable();
        String enc = encryptor.encrypt(plaintext, null);
        if (!enc.startsWith(AXIOM_PREFIX)) {
            throw new IllegalStateException("Cifratura fallita (formato inatteso)");
        }
        return PREFIX + enc.substring(AXIOM_PREFIX.length());
    }

    /**
     * @throws IllegalStateException se il valore è malformato, manomesso o cifrato con un'altra chiave
     */
    public String decrypt(String encrypted) {
        if (encrypted == null) return null;
        requireAvailable();
        if (!encrypted.startsWith(PREFIX)) {
            throw new IllegalStateException("Formato segreto cifrato non supportato");
        }
        String payload = encrypted.substring(PREFIX.length());
        byte[] all;
        try {
            all = Base64.getDecoder().decode(payload);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Impossibile decifrare il segreto (chiave errata o dato manomesso)", e);
        }
        if (all.length < IV_BYTES + TAG_BYTES) throw new IllegalStateException("Segreto cifrato troppo corto");
        try {
            return encryptor.decrypt(AXIOM_PREFIX + payload, null);
        } catch (IllegalStateException e) {
            throw new IllegalStateException("Impossibile decifrare il segreto (chiave errata o dato manomesso)", e);
        }
    }
}
