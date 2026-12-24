package com.modules.mainapp.superadmin;

import com.modules.authmodule.model.AgencyJpa;
import com.modules.authmodule.model.User;
import com.modules.authmodule.model.subscription.PlanCode;
import com.modules.authmodule.model.superadmin.AgencyAdminInfoJpa;
import com.modules.authmodule.model.superadmin.SubscriptionStatus;
import com.modules.authmodule.model.superadmin.SuperadminAction;
import com.modules.authmodule.repository.AgencyRepository;
import com.modules.authmodule.repository.UserRepository;
import com.modules.authmodule.repository.superadmin.AgencyAdminInfoRepository;
import com.modules.authmodule.service.AuthService;
import com.modules.authmodule.service.SubscriptionRules;
import com.modules.common.dto.StyleDto;
import com.modules.common.finders.StyleUtils;
import com.modules.common.logs.errorlog.ErrorLog;
import com.modules.common.model.enums.Role;
import com.modules.common.utilities.Utilities;
import com.modules.mainapp.siteaccess.SiteAccessService;
import com.modules.mainapp.superadmin.SuperadminDtos.DemoVenueActivate;
import com.modules.mainapp.superadmin.SuperadminDtos.DemoVenueActivated;
import com.modules.mainapp.superadmin.SuperadminDtos.DemoVenueCreate;
import com.modules.mainapp.superadmin.SuperadminDtos.DemoVenueCreated;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.regex.Pattern;

/**
 * Locali dimostrativi creati dal superadmin per un potenziale cliente: nascono già protetti da password (anteprima
 * riservata), con tutti i moduli in prova e senza inviare email a nessuno.
 * <p>
 * Il titolare è un utente tecnico con una password casuale che non viene mai restituita: si lavora sul locale con
 * l'accesso di supporto ({@link SuperadminService#impersonate}). Se il cliente accetta, {@link #activate}
 * assegna l'account al titolare vero.
 * <p>
 * L'etichetta {@link #DEMO_PLAN} nel campo "plan" distingue i locali demo: solo questi si possono eliminare da qui.
 * Con l'attivazione l'etichetta cambia e il locale non è più eliminabile da qui.
 */
@Service
public class DemoVenueService {

    public static final String DEMO_PLAN = "DEMO";
    /** Etichetta dopo l'attivazione: si può cambiare liberamente dal pannello. */
    static final String ACTIVATED_PLAN = "Attivato da demo";
    static final int DEFAULT_TRIAL_DAYS = 90;
    static final int MAX_TRIAL_DAYS = 365;
    static final int NAME_MAX = 100;
    /** Minuscole, cifre e trattini: va bene sia nel percorso sia come sottodominio. */
    private static final Pattern LOCALNAME = Pattern.compile("^[a-z0-9](?:[a-z0-9-]{1,37}[a-z0-9])$");
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]{1,64}@[^@\\s]+\\.[^@\\s]+$");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final AgencyRepository agencyRepository;
    private final UserRepository userRepository;
    private final AgencyAdminInfoRepository adminInfoRepository;
    private final SuperadminAuditService auditService;
    private final SiteAccessService siteAccessService;
    private final StyleUtils styleUtils;
    private final Utilities utilities;
    private final PasswordEncoder passwordEncoder;

    public DemoVenueService(AgencyRepository agencyRepository,
                            UserRepository userRepository,
                            AgencyAdminInfoRepository adminInfoRepository,
                            SuperadminAuditService auditService,
                            SiteAccessService siteAccessService,
                            StyleUtils styleUtils,
                            Utilities utilities,
                            PasswordEncoder passwordEncoder) {
        this.agencyRepository = agencyRepository;
        this.userRepository = userRepository;
        this.adminInfoRepository = adminInfoRepository;
        this.auditService = auditService;
        this.siteAccessService = siteAccessService;
        this.styleUtils = styleUtils;
        this.utilities = utilities;
        this.passwordEncoder = passwordEncoder;
    }

    @Transactional
    public DemoVenueCreated create(DemoVenueCreate body, SuperadminService.Actor actor) {
        if (body == null) throw error(HttpStatus.BAD_REQUEST, "Dati mancanti");
        String localname = text(body.localname());
        String name = text(body.name());
        String email = text(body.ownerEmail());
        if (!LOCALNAME.matcher(localname).matches()) {
            throw error(HttpStatus.BAD_REQUEST, "localname non valido: 3-39 caratteri tra minuscole, cifre e trattini");
        }
        if (AuthService.isReservedLocalname(localname)) throw error(HttpStatus.BAD_REQUEST, "Nome locale non disponibile");
        if (name.isEmpty() || name.length() > NAME_MAX) {
            throw error(HttpStatus.BAD_REQUEST, "name obbligatorio (max " + NAME_MAX + " caratteri)");
        }
        if (!EMAIL.matcher(email).matches()) throw error(HttpStatus.BAD_REQUEST, "ownerEmail non valida");
        // Un locale demo senza password sarebbe una pagina pubblica col nome di un'attività che non l'ha chiesta
        if (body.sitePassword() == null || body.sitePassword().isBlank()) {
            throw error(HttpStatus.BAD_REQUEST, "sitePassword obbligatoria per un locale demo");
        }
        int days = body.trialDays() == null ? DEFAULT_TRIAL_DAYS : body.trialDays();
        if (days < 1 || days > MAX_TRIAL_DAYS) throw error(HttpStatus.BAD_REQUEST, "trialDays tra 1 e " + MAX_TRIAL_DAYS);

        // findByHostLabel ignora maiuscole e "_"/"-": "Dogana_Vecia" e "dogana-vecia" sarebbero lo stesso sottodominio
        if (agencyRepository.existsByNameAndDeleted(localname, false) || !agencyRepository.findByHostLabel(localname).isEmpty()
                || userRepository.findByUsernameAndDeleted(localname, false).isPresent()) {
            throw error(HttpStatus.CONFLICT, "Esiste già un locale con questo nome");
        }
        if (!userRepository.findAllByEmailIgnoreCase(email).isEmpty()) {
            throw error(HttpStatus.CONFLICT, "Email del titolare già in uso");
        }

        OffsetDateTime trialEnd = OffsetDateTime.now().plusDays(days);
        AgencyJpa agency = new AgencyJpa(name, localname, utilities.generateOtpEmailCode(), utilities.generateOtpEmailCode());
        agency.setPlanCode(PlanCode.FREE.name());
        agency.setTrial(true);
        agency.setTrialEndAt(trialEnd);
        agency.setBillingEndAt(trialEnd);
        agency = agencyRepository.save(agency);

        User owner = new User(localname, name, "(demo)", email, passwordEncoder.encode(randomPassword()), Role.ROLE_ADMIN,
                agency.getId(), "", utilities.generateOtpEmailCode(), utilities.generateOtpEmailCode(), true);
        owner.setEmailConfirmed(true);
        owner = userRepository.save(owner);

        StyleDto style = new StyleDto();
        style.setRestaurantName(name);
        styleUtils.saveNewStyle(style, agency.getId(), owner.getId());

        AgencyAdminInfoJpa info = new AgencyAdminInfoJpa(agency.getId());
        info.setPlan(DEMO_PLAN);
        info.setSubscriptionStatus(SubscriptionStatus.TRIAL);
        info.setUpdatedAt(Instant.now());
        info.setUpdatedBy(actor.id());
        adminInfoRepository.save(info);

        siteAccessService.setPassword(agency.getId(), body.sitePassword().strip());

        audit(actor, agency.getId(), "locale demo creato: " + localname);
        ErrorLog.logger.info("Superadmin {}: creato il locale demo {} ({})", actor.id(), agency.getId(), localname);
        return new DemoVenueCreated(agency.getId(), localname, trialEnd.toString());
    }

    /**
     * Il cliente ha accettato: l'account tecnico diventa il suo, con la sua email e una password provvisoria che si
     * vede solo in questa risposta (nel database c'è l'hash, nel registro niente). Il titolare la cambia dal Profilo.
     * Menu, sito, pacchetto e password del sito non cambiano; da qui in poi il locale non è più eliminabile come demo.
     * I mesi di Base gratuito partono oggi, come per chi si registra da solo.
     */
    @Transactional
    public DemoVenueActivated activate(long idAgency, DemoVenueActivate body, SuperadminService.Actor actor) {
        if (body == null) throw error(HttpStatus.BAD_REQUEST, "Dati mancanti");
        String email = text(body.ownerEmail());
        String name = text(body.ownerName());
        if (!EMAIL.matcher(email).matches()) throw error(HttpStatus.BAD_REQUEST, "Email del titolare non valida");
        if (name.isEmpty() || name.length() > NAME_MAX) throw error(HttpStatus.BAD_REQUEST, "Nome del titolare obbligatorio");
        AgencyJpa agency = findDemo(idAgency);
        User owner = userRepository.findFirstByIdAgencyAndRoleAndDeletedOrderByCreatedAtAscIdAsc(
                        idAgency, Role.ROLE_ADMIN.name(), false)
                .orElseThrow(() -> error(HttpStatus.NOT_FOUND, "Nessun amministratore attivo per questo locale"));
        boolean taken = userRepository.findAllByEmailIgnoreCase(email).stream().anyMatch(u -> !u.getId().equals(owner.getId()));
        if (taken) throw error(HttpStatus.CONFLICT, "Email già usata da un altro account DineUp");

        String password = temporaryPassword();
        owner.setEmail(email);
        owner.setName(name);
        owner.setSurname(text(body.ownerSurname()));
        owner.setPhoneNumber(text(body.ownerPhone()));
        owner.setPassword(passwordEncoder.encode(password));
        owner.setEmailConfirmed(true);
        userRepository.save(owner);

        AgencyAdminInfoJpa info = adminInfoRepository.findById(idAgency).orElseGet(() -> new AgencyAdminInfoJpa(idAgency));
        info.setPlan(ACTIVATED_PLAN);
        info.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
        info.setActiveFrom(LocalDate.now(SuperadminService.PANEL_ZONE));
        info.setUpdatedAt(Instant.now());
        info.setUpdatedBy(actor.id());
        adminInfoRepository.save(info);

        agency.setBaseFreeUntil(SubscriptionRules.newBaseFreeUntil(OffsetDateTime.now()));
        agencyRepository.save(agency);

        audit(actor, idAgency, "locale demo attivato per il titolare " + email + "; baseFreeUntil: " + agency.getBaseFreeUntil());
        ErrorLog.logger.info("Superadmin {}: attivato il locale demo {} ({})", actor.id(), idAgency, agency.getName());
        return new DemoVenueActivated(email, password);
    }

    /**
     * Elimina un locale demo (es. il locale contattato non è interessato): cancellazione logica come nel resto
     * dell'app, il sito risponde subito "non trovato". Nome ed email tornano liberi.
     */
    @Transactional
    public void delete(long idAgency, SuperadminService.Actor actor) {
        AgencyJpa agency = findDemo(idAgency);

        OffsetDateTime now = OffsetDateTime.now();
        for (User u : userRepository.findAllByIdAgencyOrderByCreatedAtAscIdAsc(idAgency)) {
            if (u.isDeleted()) continue;
            u.setDeleted(true);
            u.setDeletedAt(now);
            u.setSsoSubject(null);
            u.setEmail("deleted_" + u.getId() + "_" + u.getEmail());
            u.setUsername("deleted_" + u.getId() + "_" + u.getUsername());
            userRepository.save(u);
        }
        agency.setDeleted(true);
        agency.setDeletedAt(now);
        agencyRepository.save(agency);
        audit(actor, idAgency, "locale demo eliminato: " + agency.getName());
        ErrorLog.logger.info("Superadmin {}: eliminato il locale demo {}", actor.id(), idAgency);
    }

    /**
     * Si riusa SUBSCRIPTION_UPDATE: Hibernate ha creato la colonna "action" con un CHECK sui valori dell'enum e
     * ddl-auto=update non lo aggiorna, quindi un valore nuovo fallirebbe sui database esistenti.
     */
    private void audit(SuperadminService.Actor actor, long idAgency, String detail) {
        auditService.record(actor.id(), actor.email(), idAgency, SuperadminAction.SUBSCRIPTION_UPDATE, detail, actor.ip());
    }

    private AgencyJpa findDemo(long idAgency) {
        AgencyJpa agency = agencyRepository.findByIdAndDeleted(idAgency, false)
                .orElseThrow(() -> error(HttpStatus.NOT_FOUND, "Locale non trovato"));
        boolean demo = adminInfoRepository.findById(idAgency).map(i -> DEMO_PLAN.equals(i.getPlan())).orElse(false);
        if (!demo) throw error(HttpStatus.CONFLICT, "Non è un locale demo: operazione non possibile da qui");
        return agency;
    }

    /** 12 caratteri facili da dettare: niente 0/O, 1/l/I. */
    private static String temporaryPassword() {
        String alphabet = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKMNPQRSTUVWXYZ23456789";
        StringBuilder sb = new StringBuilder(12);
        for (int i = 0; i < 12; i++) sb.append(alphabet.charAt(RANDOM.nextInt(alphabet.length())));
        return sb.toString();
    }

    private static String randomPassword() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static String text(String v) {
        return v == null ? "" : v.strip();
    }

    private static ResponseStatusException error(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }
}
