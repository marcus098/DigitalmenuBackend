package com.modules.authmodule.sso;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static com.modules.common.utilities.Constants.ROLE_ADMIN;
import static com.modules.common.utilities.Constants.ROLE_SUPERADMIN;
import static com.modules.common.utilities.Constants.ROLE_WAITER;

/**
 * Identità letta dai claim dei token di Keycloak. I ruoli vengono da {@code resource_access.<client id>.roles}
 * (gruppi {@code /app-digitalmenu/<RUOLO>}): solo SUPERADMIN, OWNER e WAITER contano, gli altri sono ignorati.
 * preferred_username non è mai usato per collegare gli account. L'email è sempre in minuscolo.
 */
public record SsoIdentity(String subject, String email, boolean emailVerified, Set<String> roles) {

    public static final String SUPERADMIN = "SUPERADMIN";
    public static final String OWNER = "OWNER";
    public static final String WAITER = "WAITER";

    public SsoIdentity {
        roles = roles == null ? Set.of() : Set.copyOf(roles);
    }

    /**
     * @param idClaims     claim dell'ID token (sub, email, email_verified; ruoli se il mapper li aggiunge)
     * @param accessClaims claim dell'access token (può essere null): ruoli se non sono nell'ID token
     */
    public static SsoIdentity from(Map<String, Object> idClaims, Map<String, Object> accessClaims, String clientId) {
        String subject = string(idClaims.get("sub"));
        if (subject == null) {
            throw new SsoException(SsoException.FAILED, "ID token senza sub");
        }
        Set<String> roles = clientRoles(idClaims, clientId) != null || accessClaims == null
                ? resolveRoles(idClaims, clientId) : resolveRoles(accessClaims, clientId);
        String email = string(idClaims.get("email"));
        email = email == null ? null : email.toLowerCase(Locale.ROOT);
        boolean verified = Boolean.TRUE.equals(idClaims.get("email_verified"))
                || "true".equals(string(idClaims.get("email_verified")));
        return new SsoIdentity(subject, email, verified, roles);
    }

    /** Ruoli DineUp del client (SUPERADMIN, OWNER, WAITER) presenti nei claim; vuoto se nessuno. */
    public static Set<String> resolveRoles(Map<String, Object> claims, String clientId) {
        Collection<?> roles = clientRoles(claims, clientId);
        Set<String> out = new LinkedHashSet<>();
        if (roles != null) {
            for (String r : new String[]{SUPERADMIN, OWNER, WAITER}) {
                if (roles.contains(r)) {
                    out.add(r);
                }
            }
        }
        return out;
    }

    /** Ruolo locale (users.role) concesso da un ruolo di Keycloak, null se il ruolo non è riconosciuto. */
    public static String localRole(String keycloakRole) {
        if (keycloakRole == null) {
            return null;
        }
        return switch (keycloakRole) {
            case SUPERADMIN -> ROLE_SUPERADMIN;
            case OWNER -> ROLE_ADMIN;
            case WAITER -> ROLE_WAITER;
            default -> null;
        };
    }

    /** True se uno dei ruoli di Keycloak concede esattamente il ruolo locale dell'utente (rider e altri: mai). */
    public boolean grants(String localRole) {
        return localRole != null && roles.stream().anyMatch(r -> localRole.equals(localRole(r)));
    }

    public boolean hasAnyRole() {
        return !roles.isEmpty();
    }

    private static Collection<?> clientRoles(Map<String, Object> claims, String clientId) {
        if (claims != null && claims.get("resource_access") instanceof Map<?, ?> access
                && access.get(clientId) instanceof Map<?, ?> client
                && client.get("roles") instanceof Collection<?> roles) {
            return roles;
        }
        return null;
    }

    private static String string(Object value) {
        if (value == null) {
            return null;
        }
        String s = value.toString().trim();
        return s.isEmpty() ? null : s;
    }
}
