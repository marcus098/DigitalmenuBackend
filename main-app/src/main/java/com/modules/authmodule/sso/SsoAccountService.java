package com.modules.authmodule.sso;

import com.modules.authmodule.model.AgencyJpa;
import com.modules.authmodule.model.User;
import com.modules.authmodule.repository.AgencyRepository;
import com.modules.authmodule.repository.UserRepository;
import com.modules.authmodule.service.AuthService;
import com.modules.common.logs.errorlog.ErrorLog;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

import static com.modules.common.utilities.Constants.ROLE_SUPERADMIN;

/**
 * Utente DineUp per un'identità Account Axiom. Gli utenti appartengono a un locale: l'SSO non crea mai utenti e non
 * cambia ruolo, email o dati dell'utente, al massimo lo collega (users.sso_subject).
 * <ol>
 *   <li>utente già collegato a quel {@code sub} e non eliminato;</li>
 *   <li>altrimenti, solo se Keycloak dichiara l'email verificata ({@code email_verified}), l'utente con la stessa email
 *       (maiuscole/minuscole ignorate) non collegato a un altro Account Axiom: viene collegato;</li>
 *   <li>altrimenti {@code not_linked}.</li>
 * </ol>
 * Il ruolo dell'utente deve essere concesso da uno dei ruoli Keycloak del client (SUPERADMIN ↔ ROLE_SUPERADMIN,
 * OWNER ↔ ROLE_ADMIN, WAITER ↔ ROLE_WAITER), altrimenti {@code no_access} (rider e altri ruoli: sempre). Utente
 * eliminato, locale eliminato o bloccato: {@code disabled}. Email non confermata e camerieri non approvati seguono le
 * regole del login con password allo scambio del codice (408/406, AuthService#authenticatedLogin).
 */
@Service
public class SsoAccountService {

    @Autowired
    private UserRepository userRepository;
    @Autowired
    private AgencyRepository agencyRepository;
    @Autowired
    private AuthService authService;

    public SsoAccountService() {
    }

    /** Per i test. */
    SsoAccountService(UserRepository userRepository, AgencyRepository agencyRepository, AuthService authService) {
        this.userRepository = userRepository;
        this.agencyRepository = agencyRepository;
        this.authService = authService;
    }

    /** Trova (ed eventualmente collega) l'utente e verifica che possa entrare. Lancia SsoException se no. */
    @Transactional
    public User resolveAndLink(SsoIdentity identity) {
        User user = resolveUser(identity);
        boolean newLink = user.getSsoSubject() == null;
        checkAccess(user, identity);
        if (newLink) {
            user.setSsoSubject(identity.subject());
            user = userRepository.save(user);
            ErrorLog.logger.info("Account Axiom collegato all'utente {} (email verificata)", user.getId());
        }
        return user;
    }

    /** Applica le regole di collegamento; non salva e non collega. */
    User resolveUser(SsoIdentity identity) {
        if (!identity.hasAnyRole()) {
            throw new SsoException(SsoException.NO_ACCESS, "Nessun ruolo DineUp nell'Account Axiom (gruppo app-digitalmenu)");
        }
        Optional<User> bySubject = userRepository.findBySsoSubject(identity.subject());
        if (bySubject.isPresent()) {
            User u = bySubject.get();
            if (u.isDeleted()) {
                throw new SsoException(SsoException.DISABLED, "Utente " + u.getId() + " eliminato");
            }
            return u;
        }
        if (!identity.emailVerified() || identity.email() == null) {
            throw new SsoException(SsoException.NOT_LINKED, "Account Axiom non collegato e senza email verificata");
        }
        List<User> byEmail = userRepository.findAllByEmailIgnoreCase(identity.email());
        List<User> active = byEmail.stream().filter(u -> !u.isDeleted()).toList();
        if (active.isEmpty()) {
            if (!byEmail.isEmpty()) {
                throw new SsoException(SsoException.DISABLED, "Utente con questa email eliminato");
            }
            throw new SsoException(SsoException.NOT_LINKED, "Nessun utente DineUp con l'email dell'Account Axiom");
        }
        if (active.size() > 1) {
            throw new SsoException(SsoException.FAILED, "Più utenti DineUp con la stessa email (maiuscole/minuscole diverse)");
        }
        User u = active.get(0);
        if (u.getSsoSubject() != null) {
            throw new SsoException(SsoException.FAILED,
                    "L'utente " + u.getId() + " è già collegato a un altro Account Axiom");
        }
        return u;
    }

    /** Ruolo concesso da Keycloak, locale esistente e non bloccato. */
    void checkAccess(User user, SsoIdentity identity) {
        if (!identity.grants(user.getRole())) {
            throw new SsoException(SsoException.NO_ACCESS, "Il ruolo " + user.getRole() + " dell'utente " + user.getId()
                    + " non è concesso dai ruoli dell'Account Axiom " + identity.roles());
        }
        if (ROLE_SUPERADMIN.equals(user.getRole())) {
            return;
        }
        AgencyJpa agency = user.getIdAgency() == null ? null
                : agencyRepository.findByIdAndDeleted(user.getIdAgency(), false).orElse(null);
        if (agency == null) {
            throw new SsoException(SsoException.DISABLED, "Locale dell'utente " + user.getId() + " inesistente o eliminato");
        }
        if (authService.isAgencyBlocked(agency)) {
            throw new SsoException(SsoException.DISABLED, "Locale " + agency.getId() + " bloccato");
        }
    }
}
