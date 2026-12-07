package com.modules.common.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Le configurazioni dei server (file e variabili d'ambiente) restano valide con Spring Boot 4. */
class LegacyPropertiesEnvironmentPostProcessorTest {

    private static StandardEnvironment env(Map<String, Object> file, Map<String, Object> osEnv) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addLast(new SystemEnvironmentPropertySource("testOsEnv", osEnv));
        env.getPropertySources().addLast(new MapPropertySource("applicationProperties", file));
        new LegacyPropertiesEnvironmentPostProcessor().postProcessEnvironment(env, new SpringApplication());
        return env;
    }

    private static String bound(StandardEnvironment env, String key) {
        return Binder.get(env).bind(key, String.class).orElse(null);
    }

    @Test
    void mongoUriFromApplicationProperties() {
        StandardEnvironment env = env(Map.of("spring.data.mongodb.uri", "mongodb://file:27017/menu"), Map.of());
        assertEquals("mongodb://file:27017/menu", env.getProperty("spring.mongodb.uri"));
        assertEquals("mongodb://file:27017/menu", bound(env, "spring.mongodb.uri"));
    }

    @Test
    void mongoUriFromDockerComposeEnvVarWinsOverFile() {
        StandardEnvironment env = env(Map.of("spring.data.mongodb.uri", "mongodb://file:27017/menu"),
                Map.of("SPRING_DATA_MONGODB_URI", "mongodb://mongodb:27017/digitalmenu"));
        assertEquals("mongodb://mongodb:27017/digitalmenu", bound(env, "spring.mongodb.uri"));
    }

    @Test
    void explicitNewKeyIsNotOverridden() {
        StandardEnvironment env = env(Map.of("spring.data.mongodb.uri", "mongodb://old/db", "spring.mongodb.uri", "mongodb://new/db"), Map.of());
        assertEquals("mongodb://new/db", bound(env, "spring.mongodb.uri"));
    }

    @Test
    void noMongoConfigNoMapping() {
        StandardEnvironment env = env(Map.of(), Map.of());
        assertNull(env.getProperty("spring.mongodb.uri"));
    }

    @Test
    void otherRenamedMongoKeys() {
        StandardEnvironment env = env(Map.of("spring.data.mongodb.database", "menu", "spring.data.mongodb.uuid-representation", "standard"), Map.of());
        assertEquals("menu", env.getProperty("spring.mongodb.database"));
        assertEquals("standard", env.getProperty("spring.mongodb.representation.uuid"));
    }

    @Test
    void jacksonAndJwtDefaults() {
        StandardEnvironment env = env(Map.of("jwt.application.jwt_expiration", "86400000",
                "jwt.application.jwt_expiration_check", "26400000"), Map.of());
        assertEquals("true", env.getProperty("spring.jackson.use-jackson2-defaults"));
        assertEquals("true", env.getProperty("axiom.auth.jwt.force-hs256"));
        assertEquals("false", env.getProperty("axiom.auth.jwt.emit-roles-claim"));
        assertEquals("false", env.getProperty("axiom.auth.jwt.emit-role-claim"));
        assertEquals("false", env.getProperty("axiom.auth.jwt.emit-token-version-claim"));
        assertEquals("86400000", env.getProperty("axiom.auth.jwt.expiration-ms"));
        assertEquals("26400000", env.getProperty("axiom.auth.jwt.renewal-threshold-ms"));
    }

    @Test
    void explicitPropertiesWinOverDefaults() {
        StandardEnvironment env = env(Map.of("spring.jackson.use-jackson2-defaults", "false"), Map.of());
        assertEquals("false", env.getProperty("spring.jackson.use-jackson2-defaults"));
    }

    @Test
    void uploadLimitFollowsMultipart() {
        StandardEnvironment env = env(Map.of("spring.servlet.multipart.max-file-size", "10MB"), Map.of());
        assertEquals("10485760", env.getProperty("axiom.security.upload.max-bytes"));
        assertEquals("false", env.getProperty("axiom.security.upload.auto-filter-enabled"));
    }
}
