package com.modules.common.config;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.util.unit.DataSize;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Compatibilità della configurazione con Spring Boot 4 e con le librerie axiom-common, per main-app e webflux.
 * <p>
 * Gli application.properties dei server (e le variabili d'ambiente del docker-compose) restano quelli di prima:
 * qui si aggiunge, con la precedenza più bassa, una sorgente di property che
 * <ul>
 *   <li>riporta le chiavi rinominate da Boot 4 (es. {@code spring.data.mongodb.uri} / {@code SPRING_DATA_MONGODB_URI}
 *   → {@code spring.mongodb.uri}) sui nuovi nomi, solo se il nuovo nome non è già impostato;</li>
 *   <li>imposta i default che mantengono il comportamento precedente (JSON come Jackson 2, token JWT identici);</li>
 *   <li>collega le property storiche del progetto ({@code jwt.application.*}, {@code spring.servlet.multipart.*}) a
 *   quelle delle librerie {@code axiom.*}.</li>
 * </ul>
 * Qualsiasi property impostata esplicitamente (file, variabili d'ambiente, argomenti) ha la precedenza.
 * Registrato in {@code META-INF/spring.factories}: vale anche per i test {@code @SpringBootTest}.
 */
public class LegacyPropertiesEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    public static final String PROPERTY_SOURCE_NAME = "digitalmenuLegacyDefaults";

    /** Chiavi spostate da Spring Boot 4 (rimosse, non solo deprecate): vecchio nome → nuovo nome. */
    static final Map<String, String> RENAMED = new LinkedHashMap<>();

    static {
        // Boot 4: le property del driver MongoDB non sono più sotto spring.data.mongodb
        for (String key : new String[]{"uri", "host", "port", "database", "username", "password",
                "authentication-database", "replica-set-name", "additional-hosts", "protocol",
                "ssl.enabled", "ssl.bundle"}) {
            RENAMED.put("spring.data.mongodb." + key, "spring.mongodb." + key);
        }
        RENAMED.put("spring.data.mongodb.uuid-representation", "spring.mongodb.representation.uuid");
        RENAMED.put("spring.data.mongodb.grid-fs-database", "spring.data.mongodb.gridfs.database");
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication application) {
        Map<String, Object> props = new LinkedHashMap<>();

        RENAMED.forEach((oldKey, newKey) -> {
            if (env.containsProperty(oldKey) && !env.containsProperty(newKey)) {
                props.put(newKey, "${" + oldKey + "}");
            }
        });

        // ---- Jackson 3: stesso JSON di Jackson 2 per risposte e richieste HTTP ----
        props.put("spring.jackson.use-jackson2-defaults", "true");
        // Con i default di Jackson 2 serve per i DTO di richiesta con solo il costruttore con argomenti
        props.put("spring.jackson.mapper.detect-parameter-names", "true");

        // ---- PostgreSQL (solo main-app) ----
        // Spring terrebbe una connessione per tutta la richiesta, anche mentre aspetta AxiomAI (fino a 120 secondi),
        // Stripe o una email: poche richieste lente finirebbero le connessioni di tutti. Così ogni operazione prende
        // la sua e la restituisce subito. Regge perché nessuna entità ha relazioni lette dopo (LazyRelationsTest).
        props.put("spring.jpa.open-in-view", "false");

        // ---- Posta ----
        // Di suo JavaMail aspetta per sempre un server di posta che non risponde
        props.put("spring.mail.properties.mail.smtp.connectiontimeout", "5000");
        props.put("spring.mail.properties.mail.smtp.timeout", "10000");
        props.put("spring.mail.properties.mail.smtp.writetimeout", "10000");

        // ---- JWT (axiom-auth-starter): token identici a quelli emessi prima della migrazione ----
        // Stessa chiave (jwt.application.key, letta già dallo starter), firma sempre HS256 anche con chiavi da 64 byte,
        // nessun claim aggiuntivo ("roles", "role", "tv"): i claim li decide JwtService (sub=username, email, id, imp...).
        props.put("axiom.auth.jwt.force-hs256", "true");
        props.put("axiom.auth.jwt.emit-roles-claim", "false");
        props.put("axiom.auth.jwt.emit-role-claim", "false");
        props.put("axiom.auth.jwt.emit-token-version-claim", "false");
        if (env.containsProperty("jwt.application.jwt_expiration")) {
            props.put("axiom.auth.jwt.expiration-ms", "${jwt.application.jwt_expiration}");
        }
        if (env.containsProperty("jwt.application.jwt_expiration_check")) {
            props.put("axiom.auth.jwt.renewal-threshold-ms", "${jwt.application.jwt_expiration_check}");
        }
        // ---- Accesso con "Account Axiom" (Keycloak, solo main-app; docs/SSO.md) ----
        // Spento finché il container non riceve AXIOM_SSO_ENABLED=true con issuer, client secret e redirect URI.
        // Le app.sso.* impostate nei file hanno la precedenza.
        props.put("app.sso.enabled", "${AXIOM_SSO_ENABLED:false}");
        props.put("app.sso.issuer", "${AXIOM_SSO_ISSUER:}");
        props.put("app.sso.client-id", "${AXIOM_SSO_CLIENT_ID:digitalmenu}");
        props.put("app.sso.client-secret", "${AXIOM_SSO_CLIENT_SECRET:}");
        props.put("app.sso.redirect-uri", "${AXIOM_SSO_REDIRECT_URI:}");
        props.put("app.sso.web-url", "${AXIOM_SSO_WEB_URL:}");
        props.put("app.sso.allow-insecure-http", "${AXIOM_SSO_ALLOW_INSECURE_HTTP:false}");
        // Client PKCE pubblico dello starter (AxiomSsoClient) non usato: l'SSO passa da app.sso.* (SsoConfig)
        props.put("axiom.auth.sso.enabled", "false");

        // ---- axiom-security-starter (solo main-app) ----
        props.put("axiom.security.app-name", "digitalmenu");
        // Controllo automatico degli upload multipart spento: rifiuterebbe file legittimi che oggi passano
        // (es. foto .png che in realtà sono JPEG, nomi con "..", file .html/.js nel file manager) con un 422 in un
        // formato diverso dalle nostre risposte. Vedi docs/MIGRAZIONE_BOOT4.md per attivarlo.
        props.put("axiom.security.upload.auto-filter-enabled", "false");
        // Stesso limite di spring.servlet.multipart.max-file-size (lo starter ha 50 MB di default)
        String maxFileSize = env.getProperty("spring.servlet.multipart.max-file-size");
        if (maxFileSize != null && !maxFileSize.isBlank()) {
            try {
                props.put("axiom.security.upload.max-bytes", Long.toString(DataSize.parse(maxFileSize.trim()).toBytes()));
            } catch (IllegalArgumentException ignored) {
                // valore non valido: ci pensa Spring a segnalarlo per spring.servlet.multipart
            }
        }

        env.getPropertySources().addLast(new MapPropertySource(PROPERTY_SOURCE_NAME, props));
    }

    /** Dopo ConfigDataEnvironmentPostProcessor: i file application.properties sono già caricati. */
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
