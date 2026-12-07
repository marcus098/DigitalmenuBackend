package com.modules.servletconfiguration.security;

import com.axiomgroup.auth.config.AxiomAuthProperties;
import com.axiomgroup.auth.jwt.AxiomJwtService;
import com.modules.common.dto.UserDto;

import java.security.SecureRandom;
import java.util.Base64;

public final class SuperadminTestSupport {

    public static final long JWT_EXPIRATION = 86_400_000L;
    public static final long JWT_EXPIRATION_CHECK = 26_400_000L;

    private SuperadminTestSupport() {
    }

    public static JwtService jwtService() {
        byte[] k = new byte[64];
        new SecureRandom().nextBytes(k);
        return jwtService(Base64.getEncoder().encodeToString(k));
    }

    /** Stessa configurazione di axiom-auth-starter impostata da LegacyPropertiesEnvironmentPostProcessor. */
    public static JwtService jwtService(String base64Key) {
        AxiomAuthProperties.Jwt props = new AxiomAuthProperties.Jwt();
        props.setSecretKey(base64Key);
        props.setExpirationMs(JWT_EXPIRATION);
        props.setRenewalThresholdMs(JWT_EXPIRATION_CHECK);
        props.setForceHs256(true);
        props.setEmitRolesClaim(false);
        props.setEmitRoleClaim(false);
        props.setEmitTokenVersionClaim(false);
        return new JwtService(new AxiomJwtService(props), JWT_EXPIRATION, JWT_EXPIRATION_CHECK);
    }

    public static UserDto user(long id, String username, String email, String role, long idAgency) {
        return new UserDto(id, username, email, role, null, idAgency, true, false, null, null, null, "Mario", "Rossi");
    }
}
