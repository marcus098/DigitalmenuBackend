package com.modules.authmodule.sso;

import com.modules.authmodule.model.AgencyJpa;
import com.modules.authmodule.model.User;
import com.modules.authmodule.repository.AgencyRepository;
import com.modules.authmodule.repository.UserRepository;
import com.modules.authmodule.service.AuthService;
import com.modules.common.model.enums.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Collegamento degli utenti DineUp all'Account Axiom: per sub, per email verificata (maiuscole ignorate), mai creati;
 * ruolo concesso da Keycloak; utenti e locali eliminati o bloccati.
 */
class SsoAccountServiceTest {

    private UserRepository users;
    private AgencyRepository agencies;
    private AuthService authService;
    private SsoAccountService service;
    private AgencyJpa agency;

    @BeforeEach
    void setUp() {
        users = mock(UserRepository.class);
        agencies = mock(AgencyRepository.class);
        authService = mock(AuthService.class);
        when(users.findBySsoSubject(anyString())).thenReturn(Optional.empty());
        when(users.findAllByEmailIgnoreCase(anyString())).thenReturn(List.of());
        when(users.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
        agency = new AgencyJpa("Pizzeria", "pizzeria");
        agency.setId(7L);
        when(agencies.findByIdAndDeleted(7L, false)).thenReturn(Optional.of(agency));
        when(authService.isAgencyBlocked(any())).thenReturn(false);
        service = new SsoAccountService(users, agencies, authService);
    }

    private static User user(long id, String email, Role role, String sub) {
        User u = new User("pizzeria" + id, "Mario", "Rossi", email, "hash", role,
                role == Role.ROLE_SUPERADMIN ? null : 7L, null, null, null, true);
        u.setId(id);
        u.setEmailConfirmed(true);
        u.setSsoSubject(sub);
        return u;
    }

    private static SsoIdentity identity(String email, boolean verified, String... roles) {
        return new SsoIdentity("sub-1", email, verified, Set.of(roles));
    }

    private static void assertCode(String code, Executable call) {
        assertThatThrownBy(call::execute).isInstanceOf(SsoException.class)
                .satisfies(e -> assertThat(((SsoException) e).code()).isEqualTo(code));
    }

    @Test
    void linkedUserIsFoundBySubjectAndNotChanged() {
        User linked = user(1, "owner@pizzeria.it", Role.ROLE_ADMIN, "sub-1");
        when(users.findBySsoSubject("sub-1")).thenReturn(Optional.of(linked));

        User u = service.resolveAndLink(identity("altra@email.it", true, "OWNER"));

        assertThat(u).isSameAs(linked);
        // Email e ruolo locali non vengono mai presi da Keycloak
        assertThat(u.getEmail()).isEqualTo("owner@pizzeria.it");
        assertThat(u.getRole()).isEqualTo("ROLE_ADMIN");
        verify(users, never()).save(any());
    }

    @Test
    void existingUserIsLinkedByVerifiedEmailIgnoringCase() {
        User existing = user(2, "Owner@Pizzeria.it", Role.ROLE_ADMIN, null);
        when(users.findAllByEmailIgnoreCase("owner@pizzeria.it")).thenReturn(List.of(existing));

        User u = service.resolveAndLink(identity("owner@pizzeria.it", true, "OWNER"));

        assertThat(u).isSameAs(existing);
        assertThat(u.getSsoSubject()).isEqualTo("sub-1");
        assertThat(u.getEmail()).isEqualTo("Owner@Pizzeria.it");
        assertThat(u.getRole()).isEqualTo("ROLE_ADMIN");
        verify(users).save(existing);
    }

    @Test
    void unverifiedOrMissingEmailIsNotLinked() {
        User existing = user(2, "owner@pizzeria.it", Role.ROLE_ADMIN, null);
        when(users.findAllByEmailIgnoreCase("owner@pizzeria.it")).thenReturn(List.of(existing));

        assertCode(SsoException.NOT_LINKED, () -> service.resolveAndLink(identity("owner@pizzeria.it", false, "OWNER")));
        assertCode(SsoException.NOT_LINKED, () -> service.resolveAndLink(identity(null, true, "OWNER")));
        assertThat(existing.getSsoSubject()).isNull();
        verify(users, never()).save(any());
    }

    @Test
    void noLocalAccountIsNotLinkedAndNoUserIsCreated() {
        assertCode(SsoException.NOT_LINKED, () -> service.resolveAndLink(identity("nuovo@example.com", true, "OWNER")));
        verify(users, never()).save(any());
    }

    @Test
    void userLinkedToAnotherAccountIsRejected() {
        when(users.findAllByEmailIgnoreCase("owner@pizzeria.it"))
                .thenReturn(List.of(user(2, "owner@pizzeria.it", Role.ROLE_ADMIN, "altro-sub")));
        assertCode(SsoException.FAILED, () -> service.resolveAndLink(identity("owner@pizzeria.it", true, "OWNER")));
        verify(users, never()).save(any());
    }

    @Test
    void withoutDineUpRolesNoAccess() {
        when(users.findAllByEmailIgnoreCase("owner@pizzeria.it"))
                .thenReturn(List.of(user(2, "owner@pizzeria.it", Role.ROLE_ADMIN, null)));
        assertCode(SsoException.NO_ACCESS, () -> service.resolveAndLink(identity("owner@pizzeria.it", true)));
        verify(users, never()).save(any());
    }

    @Test
    void localRoleMustBeGrantedByKeycloak() {
        User waiter = user(3, "cameriere@pizzeria.it", Role.ROLE_WAITER, null);
        when(users.findAllByEmailIgnoreCase("cameriere@pizzeria.it")).thenReturn(List.of(waiter));
        // OWNER non concede il cameriere: nessun collegamento
        assertCode(SsoException.NO_ACCESS, () -> service.resolveAndLink(identity("cameriere@pizzeria.it", true, "OWNER")));
        assertThat(waiter.getSsoSubject()).isNull();
        // WAITER sì
        assertThat(service.resolveAndLink(identity("cameriere@pizzeria.it", true, "WAITER")).getSsoSubject()).isEqualTo("sub-1");

        User owner = user(1, "owner@pizzeria.it", Role.ROLE_ADMIN, "sub-1");
        when(users.findBySsoSubject("sub-1")).thenReturn(Optional.of(owner));
        // Già collegato ma il ruolo OWNER è stato tolto su Account Axiom
        assertCode(SsoException.NO_ACCESS, () -> service.resolveAndLink(identity("owner@pizzeria.it", true, "WAITER")));
    }

    @Test
    void ridersNeverEnter() {
        when(users.findAllByEmailIgnoreCase("rider@pizzeria.it"))
                .thenReturn(List.of(user(4, "rider@pizzeria.it", Role.ROLE_DELIVERY, null)));
        assertCode(SsoException.NO_ACCESS,
                () -> service.resolveAndLink(identity("rider@pizzeria.it", true, "SUPERADMIN", "OWNER", "WAITER")));
    }

    @Test
    void superadminNeedsSuperadminRoleAndNoVenue() {
        User sa = user(5, "boss@platform.it", Role.ROLE_SUPERADMIN, null);
        when(users.findAllByEmailIgnoreCase("boss@platform.it")).thenReturn(List.of(sa));
        assertCode(SsoException.NO_ACCESS, () -> service.resolveAndLink(identity("boss@platform.it", true, "OWNER")));

        assertThat(service.resolveAndLink(identity("boss@platform.it", true, "SUPERADMIN"))).isSameAs(sa);
        verifyNoInteractions(agencies);
    }

    @Test
    void deletedUsersAreDisabled() {
        User deleted = user(1, "owner@pizzeria.it", Role.ROLE_ADMIN, "sub-1");
        deleted.setDeleted(true);
        when(users.findBySsoSubject("sub-1")).thenReturn(Optional.of(deleted));
        assertCode(SsoException.DISABLED, () -> service.resolveAndLink(identity("owner@pizzeria.it", true, "OWNER")));

        User deletedByEmail = user(2, "ex@pizzeria.it", Role.ROLE_ADMIN, null);
        deletedByEmail.setDeleted(true);
        when(users.findBySsoSubject("sub-1")).thenReturn(Optional.empty());
        when(users.findAllByEmailIgnoreCase("ex@pizzeria.it")).thenReturn(List.of(deletedByEmail));
        assertCode(SsoException.DISABLED, () -> service.resolveAndLink(identity("ex@pizzeria.it", true, "OWNER")));
        assertThat(deletedByEmail.getSsoSubject()).isNull();
    }

    @Test
    void blockedOrMissingVenueIsDisabled() {
        User owner = user(1, "owner@pizzeria.it", Role.ROLE_ADMIN, "sub-1");
        when(users.findBySsoSubject("sub-1")).thenReturn(Optional.of(owner));
        when(authService.isAgencyBlocked(agency)).thenReturn(true);
        assertCode(SsoException.DISABLED, () -> service.resolveAndLink(identity("owner@pizzeria.it", true, "OWNER")));

        when(agencies.findByIdAndDeleted(7L, false)).thenReturn(Optional.empty());
        assertCode(SsoException.DISABLED, () -> service.resolveAndLink(identity("owner@pizzeria.it", true, "OWNER")));
    }

    @Test
    void ambiguousEmailFails() {
        when(users.findAllByEmailIgnoreCase("owner@pizzeria.it")).thenReturn(List.of(
                user(1, "owner@pizzeria.it", Role.ROLE_ADMIN, null), user(2, "OWNER@pizzeria.it", Role.ROLE_ADMIN, null)));
        assertCode(SsoException.FAILED, () -> service.resolveAndLink(identity("owner@pizzeria.it", true, "OWNER")));
    }
}
