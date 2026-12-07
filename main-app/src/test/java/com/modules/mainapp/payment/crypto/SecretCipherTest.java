package com.modules.mainapp.payment.crypto;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.security.SecureRandom;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class SecretCipherTest {

    private static String randomKey() {
        byte[] k = new byte[32];
        new SecureRandom().nextBytes(k);
        return Base64.getEncoder().encodeToString(k);
    }

    @Test
    void roundTripWithRandomIv() {
        SecretCipher cipher = new SecretCipher(randomKey());
        assertTrue(cipher.isAvailable());
        String secret = "sk_test_51AbCdEfGhIjKlMnOpQrStUvWxYz0123456789";

        String a = cipher.encrypt(secret);
        String b = cipher.encrypt(secret);

        assertTrue(a.startsWith("v1:"));
        assertFalse(a.contains(secret));
        assertNotEquals(a, b, "IV casuale: due cifrature dello stesso testo devono differire");
        assertEquals(secret, cipher.decrypt(a));
        assertEquals(secret, cipher.decrypt(b));
        assertNull(cipher.encrypt(null));
        assertNull(cipher.decrypt(null));
    }

    @Test
    void tamperedCiphertextIsRejected() {
        SecretCipher cipher = new SecretCipher(randomKey());
        String enc = cipher.encrypt("whsec_abc123");
        byte[] raw = Base64.getDecoder().decode(enc.substring(3));
        raw[raw.length - 5] ^= 0x01; // modifica un byte del ciphertext/tag
        String tampered = "v1:" + Base64.getEncoder().encodeToString(raw);

        assertThrows(IllegalStateException.class, () -> cipher.decrypt(tampered));
        assertThrows(IllegalStateException.class, () -> cipher.decrypt("v2:" + enc.substring(3)));
        assertThrows(IllegalStateException.class, () -> cipher.decrypt("v1:AAAA"));
    }

    @Test
    void otherKeyCannotDecrypt() {
        String enc = new SecretCipher(randomKey()).encrypt("sup_sk_123");
        assertThrows(IllegalStateException.class, () -> new SecretCipher(randomKey()).decrypt(enc));
    }

    // ---- Compatibilità con i valori già salvati a DB (cifrati dal SecretCipher precedente ad axiom-common) ----

    private static final String FIXED_KEY = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=";
    /** Cifrato dalla versione precedente (javax.crypto diretto) con FIXED_KEY. */
    private static final String LEGACY_VALUE = "v1:TX1+4t+tGU3teM6FvftoCiXscLL7bB7m4jRV3sjN2+ljHteOIQ4/A2AwdYG7/IWxrvajAD+DTDqY8mhbIzUqLHayPlWUsATZegw=";

    @Test
    void valueEncryptedByPreviousVersionIsStillReadable() {
        assertEquals("chiave-finta-di-prova-per-il-test-di-cifratura", new SecretCipher(FIXED_KEY).decrypt(LEGACY_VALUE));
    }

    /** Decifratura come la faceva la versione precedente: i valori nuovi restano leggibili in caso di rollback. */
    private static String legacyDecrypt(String base64Key, String encrypted) throws Exception {
        assertTrue(encrypted.startsWith("v1:"));
        byte[] all = Base64.getDecoder().decode(encrypted.substring(3));
        javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        c.init(javax.crypto.Cipher.DECRYPT_MODE,
                new javax.crypto.spec.SecretKeySpec(Base64.getDecoder().decode(base64Key), "AES"),
                new javax.crypto.spec.GCMParameterSpec(128, all, 0, 12));
        return new String(c.doFinal(all, 12, all.length - 12), java.nio.charset.StandardCharsets.UTF_8);
    }

    @Test
    void newValuesKeepTheStoredFormat() throws Exception {
        String enc = new SecretCipher(FIXED_KEY).encrypt("whsec_nuovo_123");
        assertTrue(enc.startsWith("v1:") && !enc.startsWith("v1:axenc"), enc);
        assertEquals(12 + "whsec_nuovo_123".length() + 16, Base64.getDecoder().decode(enc.substring(3)).length,
                "stesso layout iv(12) + testo + tag(16)");
        assertEquals("whsec_nuovo_123", legacyDecrypt(FIXED_KEY, enc));
    }

    @Test
    void shortValueKeepsItsMessage() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> new SecretCipher(FIXED_KEY).decrypt("v1:AAAA"));
        assertEquals("Segreto cifrato troppo corto", e.getMessage());
    }

    @Test
    void missingOrInvalidKeyDisablesCipherWith503() {
        for (String key : new String[]{"", null, "REPLACE_ME", "not-base64!!", Base64.getEncoder().encodeToString(new byte[16])}) {
            SecretCipher cipher = new SecretCipher(key);
            assertFalse(cipher.isAvailable());
            ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> cipher.encrypt("x"));
            assertEquals(503, e.getStatusCode().value());
            assertEquals(SecretCipher.NOT_CONFIGURED, e.getReason());
        }
    }
}
