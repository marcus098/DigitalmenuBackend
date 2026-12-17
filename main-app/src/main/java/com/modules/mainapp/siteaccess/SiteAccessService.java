package com.modules.mainapp.siteaccess;

import com.modules.authmodule.model.AgencyJpa;
import com.modules.authmodule.repository.AgencyRepository;
import com.modules.common.logs.errorlog.ErrorLog;
import com.modules.common.model.enums.Role;
import com.modules.common.siteaccess.SiteAccessRules;
import com.modules.common.siteaccess.SiteAccessRules.Viewer;
import com.modules.common.siteaccess.SiteAccessToken;
import com.modules.mainapp.config.IpRateLimiter;
import com.modules.servletconfiguration.model.CustomUserDetails;
import com.modules.servletconfiguration.security.AuthenticatedUserProvider;
import com.modules.tablemodule.repository.TableEntityRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;

/**
 * Sito del locale protetto da password (anteprima riservata, es. il locale demo).
 * <p>
 * La password è salvata solo come hash BCrypt in {@code agencies.site_password_hash}; null = sito pubblico.
 * Chi conosce la password riceve un {@link SiteAccessToken} (12 ore) da inviare nell'header {@code X-Site-Access}.
 * Il controllo è in un solo punto: {@link #assertSiteAccess(AgencyJpa, HttpServletRequest)}, chiamato da
 * {@link SiteAccessInterceptor} per gli endpoint pubblici con il locale nel percorso e dai pochi controller che
 * ricevono il locale nel corpo o tramite il tavolo. Il menu (getAll) è servito da webflux, che usa le stesse regole.
 */
@Service
public class SiteAccessService {

    /** Tentativi di sblocco per IP e locale nella finestra. */
    static final int MAX_ATTEMPTS = 10;
    static final long ATTEMPT_WINDOW_MS = 10 * 60 * 1000L;
    static final int MIN_PASSWORD_LENGTH = 4;
    /** BCrypt considera solo i primi 72 byte. */
    static final int MAX_PASSWORD_BYTES = 72;

    public record UnlockResult(String token, Instant expiresAt) {
    }

    private final AgencyRepository agencyRepository;
    private final TableEntityRepository tableRepository;
    private final PasswordEncoder passwordEncoder;
    private final AuthenticatedUserProvider authUserProvider;
    private final IpRateLimiter rateLimiter;
    private final SiteAccessToken tokens;

    public SiteAccessService(AgencyRepository agencyRepository,
                             TableEntityRepository tableRepository,
                             PasswordEncoder passwordEncoder,
                             AuthenticatedUserProvider authUserProvider,
                             IpRateLimiter rateLimiter,
                             @Value("${jwt.application.key}") String secret) {
        this.agencyRepository = agencyRepository;
        this.tableRepository = tableRepository;
        this.passwordEncoder = passwordEncoder;
        this.authUserProvider = authUserProvider;
        this.rateLimiter = rateLimiter;
        this.tokens = new SiteAccessToken(secret);
    }

    // ── controllo ──

    /** Lancia {@link SiteLockedException} (401 SITE_LOCKED) se il sito del locale è protetto e la richiesta no. */
    public void assertSiteAccess(AgencyJpa agency, HttpServletRequest request) {
        if (agency == null || !SiteAccessRules.isProtected(agency.getSitePasswordHash())) return;
        String token = request.getHeader(SiteAccessToken.HEADER);
        // prima il token (niente query), poi l'eventuale utente autenticato
        if (token != null && tokens.isValid(token, agency.getId(), Instant.now())) return;
        if (!SiteAccessRules.isAllowed(agency.getSitePasswordHash(), agency.getId(), currentViewer(), token, tokens, Instant.now())) {
            throw new SiteLockedException();
        }
    }

    /** Per gli endpoint pubblici con il nome del locale; locale inesistente: decide l'endpoint (di solito 404). */
    public void assertForLocalname(String localname, HttpServletRequest request) {
        if (localname == null || localname.isBlank()) return;
        agencyRepository.findByNameAndDeleted(localname.strip(), false).ifPresent(a -> assertSiteAccess(a, request));
    }

    /** Per gli ordini al tavolo, che conoscono solo il tavolo. */
    public void assertForTable(long tableId, HttpServletRequest request) {
        tableRepository.findById(tableId)
                .flatMap(t -> agencyRepository.findByIdAndDeleted(t.getIdAgency(), false))
                .ifPresent(a -> assertSiteAccess(a, request));
    }

    private Viewer currentViewer() {
        CustomUserDetails details = authUserProvider.getCurrentDetails();
        if (details == null) return Viewer.ANONYMOUS;
        if (Role.ROLE_SUPERADMIN.name().equals(details.getRole())) return new Viewer(null, true);
        try {
            long idAgency = authUserProvider.getAuthenticatedUser().getIdAgency();
            return new Viewer(idAgency > 0 ? idAgency : null, false);
        } catch (RuntimeException e) {
            return Viewer.ANONYMOUS;
        }
    }

    /**
     * Token di anteprima per lo staff: il titolare (o un cameriere) del locale e il superadmin vedono il sito protetto
     * senza digitare la password, ad esempio nell'anteprima di "Personalizza aspetto". Il client pubblico non manda il
     * JWT dello staff, quindi lo chiede qui con una chiamata autenticata. Chi non è del locale: 403.
     */
    public UnlockResult previewToken(String localname) {
        AgencyJpa agency = agencyRepository.findByNameAndDeleted(localname == null ? "" : localname.strip(), false)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Locale non trovato"));
        Viewer viewer = currentViewer();
        boolean allowed = viewer.superadmin() || (viewer.idAgency() != null && viewer.idAgency().equals(agency.getId()));
        if (!allowed) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Non fai parte di questo locale");
        Instant expiresAt = Instant.now().plus(SiteAccessToken.VALIDITY);
        return new UnlockResult(tokens.issue(agency.getId(), expiresAt), expiresAt);
    }

    // ── sblocco ──

    /**
     * Verifica la password del sito e restituisce il token di accesso. Locale inesistente o non protetto: 404 / token
     * comunque emesso (non serve, ma il client non deve distinguere). Troppi tentativi: 429.
     */
    public Optional<UnlockResult> unlock(String localname, String password, String ip) {
        if (!rateLimiter.isAllowed("site-access:" + ip + ":" + localname, MAX_ATTEMPTS, ATTEMPT_WINDOW_MS)) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Troppi tentativi. Riprova tra qualche minuto.");
        }
        AgencyJpa agency = agencyRepository.findByNameAndDeleted(localname == null ? "" : localname.strip(), false)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Locale non trovato"));
        String hash = agency.getSitePasswordHash();
        if (SiteAccessRules.isProtected(hash)
                && (password == null || password.isEmpty() || !passwordEncoder.matches(password, hash))) {
            return Optional.empty();
        }
        Instant expiresAt = Instant.now().plus(SiteAccessToken.VALIDITY);
        return Optional.of(new UnlockResult(tokens.issue(agency.getId(), expiresAt), expiresAt));
    }

    // ── impostazioni (titolare e superadmin) ──

    public boolean isProtected(long idAgency) {
        return SiteAccessRules.isProtected(findAgency(idAgency).getSitePasswordHash());
    }

    @Transactional
    public void setPassword(long idAgency, String password) {
        if (password == null || password.strip().length() < MIN_PASSWORD_LENGTH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "La password deve avere almeno " + MIN_PASSWORD_LENGTH + " caratteri");
        }
        if (password.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Password troppo lunga");
        }
        AgencyJpa agency = findAgency(idAgency);
        agency.setSitePasswordHash(passwordEncoder.encode(password));
        agencyRepository.save(agency);
        ErrorLog.logger.info("Sito del locale {} protetto da password", idAgency);
    }

    @Transactional
    public void clearPassword(long idAgency) {
        AgencyJpa agency = findAgency(idAgency);
        agency.setSitePasswordHash(null);
        agencyRepository.save(agency);
        ErrorLog.logger.info("Sito del locale {}: password rimossa", idAgency);
    }

    private AgencyJpa findAgency(long idAgency) {
        return agencyRepository.findByIdAndDeleted(idAgency, false)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Locale non trovato"));
    }
}
