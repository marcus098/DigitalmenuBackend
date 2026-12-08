package com.modules.authmodule.sso;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Ruoli del client digitalmenu e loro corrispondenza con i ruoli locali. */
class SsoIdentityTest {
    private static final String CLIENT = "digitalmenu";

    private static Map<String, Object> roles(String client, String... roles) {
        return Map.of("resource_access", Map.of(client, Map.of("roles", List.of(roles))));
    }

    private static SsoIdentity identity(String... roles) {
        return new SsoIdentity("sub", "a@b.it", true, Set.of(roles));
    }

    @Test
    void onlyKnownClientRolesCount() {
        assertThat(SsoIdentity.resolveRoles(roles(CLIENT, "WAITER", "OWNER", "offline_access", "uma_authorization"), CLIENT))
                .containsExactlyInAnyOrder("OWNER", "WAITER");
        assertThat(SsoIdentity.resolveRoles(roles("altro-client", "OWNER"), CLIENT)).isEmpty();
        assertThat(SsoIdentity.resolveRoles(roles(CLIENT, "owner", "ADMIN", "RIDER"), CLIENT)).isEmpty();
        assertThat(SsoIdentity.resolveRoles(Map.of(), CLIENT)).isEmpty();
        // Ruoli del realm (realm_access) non contano
        assertThat(SsoIdentity.resolveRoles(Map.of("realm_access", Map.of("roles", List.of("SUPERADMIN"))), CLIENT)).isEmpty();
    }

    @Test
    void keycloakRoleGrantsExactlyItsLocalRole() {
        assertThat(identity("SUPERADMIN").grants("ROLE_SUPERADMIN")).isTrue();
        assertThat(identity("OWNER").grants("ROLE_ADMIN")).isTrue();
        assertThat(identity("WAITER").grants("ROLE_WAITER")).isTrue();
        // Nessuna gerarchia: OWNER non concede il cameriere, SUPERADMIN non concede il titolare
        assertThat(identity("OWNER").grants("ROLE_WAITER")).isFalse();
        assertThat(identity("SUPERADMIN").grants("ROLE_ADMIN")).isFalse();
        assertThat(identity("WAITER").grants("ROLE_ADMIN")).isFalse();
        // Rider e altri ruoli locali: mai
        assertThat(identity("SUPERADMIN", "OWNER", "WAITER").grants("ROLE_DELIVERY")).isFalse();
        assertThat(identity("SUPERADMIN", "OWNER", "WAITER").grants("ROLE_USER")).isFalse();
        assertThat(identity("OWNER", "WAITER").grants("ROLE_WAITER")).isTrue();
        assertThat(identity().grants("ROLE_ADMIN")).isFalse();
        assertThat(identity("OWNER").grants(null)).isFalse();
    }

    @Test
    void claimsMapping() {
        Map<String, Object> id = new HashMap<>(Map.of("sub", "abc", "email", " Mario.Rossi@Example.COM ", "email_verified", true,
                "preferred_username", "owner@pizzeria.it"));
        id.putAll(roles(CLIENT, "OWNER"));
        SsoIdentity identity = SsoIdentity.from(id, null, CLIENT);
        assertThat(identity.subject()).isEqualTo("abc");
        assertThat(identity.email()).isEqualTo("mario.rossi@example.com");
        assertThat(identity.emailVerified()).isTrue();
        assertThat(identity.roles()).containsExactly("OWNER");
        assertThat(identity.hasAnyRole()).isTrue();
    }

    @Test
    void rolesFromAccessTokenWhenMissingInIdToken() {
        Map<String, Object> id = Map.of("sub", "abc", "email", "a@b.it");
        assertThat(SsoIdentity.from(id, roles(CLIENT, "WAITER"), CLIENT).roles()).containsExactly("WAITER");
        // Se l'ID token ha i ruoli del client, valgono quelli
        Map<String, Object> idWithRoles = new HashMap<>(id);
        idWithRoles.putAll(roles(CLIENT, "OWNER"));
        assertThat(SsoIdentity.from(idWithRoles, roles(CLIENT, "WAITER"), CLIENT).roles()).containsExactly("OWNER");
        assertThat(SsoIdentity.from(id, null, CLIENT).hasAnyRole()).isFalse();
    }

    @Test
    void emailNotVerifiedUnlessTrue() {
        assertThat(SsoIdentity.from(Map.of("sub", "x", "email", "a@b.it"), null, CLIENT).emailVerified()).isFalse();
        assertThat(SsoIdentity.from(Map.of("sub", "x", "email", "a@b.it", "email_verified", false), null, CLIENT).emailVerified()).isFalse();
        assertThat(SsoIdentity.from(Map.of("sub", "x", "email", "a@b.it", "email_verified", "true"), null, CLIENT).emailVerified()).isTrue();
    }

    @Test
    void subjectIsRequired() {
        assertThatThrownBy(() -> SsoIdentity.from(Map.of("email", "a@b.it"), null, CLIENT)).isInstanceOf(SsoException.class);
    }
}
