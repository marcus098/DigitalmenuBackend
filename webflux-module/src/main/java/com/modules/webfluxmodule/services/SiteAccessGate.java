package com.modules.webfluxmodule.services;

import com.modules.common.model.enums.Role;
import com.modules.common.siteaccess.SiteAccessRules;
import com.modules.common.siteaccess.SiteAccessRules.Viewer;
import com.modules.common.siteaccess.SiteAccessToken;
import com.modules.webfluxmodule.models.db.AgencyR2dbc;
import com.modules.webfluxmodule.models.db.Users;
import io.r2dbc.spi.R2dbcException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/**
 * Sito protetto da password (vedi SiteAccessService in main-app): stesse regole e stesso token per gli endpoint
 * pubblici serviti da webflux (menu del cliente). La password e il token si gestiscono solo in main-app.
 */
@Service
public class SiteAccessGate {

    /** Colonna non ancora creata da main-app (ddl-auto all'avvio): nessun sito può essere protetto. */
    private static final String UNDEFINED_COLUMN = "42703";

    private final DatabaseClient databaseClient;
    private final SiteAccessToken tokens;

    public SiteAccessGate(DatabaseClient databaseClient, @Value("${jwt.application.key}") String secret) {
        this.databaseClient = databaseClient;
        this.tokens = new SiteAccessToken(secret);
    }

    /** Risposta 401 {code: SITE_LOCKED, message}. */
    public static ResponseEntity<Object> lockedResponse() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of(
                "code", SiteAccessToken.LOCKED_CODE, "message", "Anteprima riservata: serve la password"));
    }

    /** True se la richiesta può vedere il sito del locale (token nell'header {@code X-Site-Access}). */
    public Mono<Boolean> isAllowed(AgencyR2dbc agency, String token) {
        long idAgency = agency.getId();
        return passwordHash(idAgency).flatMap(hash -> {
            if (!SiteAccessRules.isProtected(hash)) return Mono.just(true);
            if (tokens.isValid(token, idAgency, Instant.now())) return Mono.just(true);
            return currentViewer().map(viewer ->
                    SiteAccessRules.isAllowed(hash, idAgency, viewer, token, tokens, Instant.now()));
        });
    }

    private Mono<String> passwordHash(long idAgency) {
        // valore inline (id numerico): il bind di DatabaseClient non è supportato dal driver in uso (vedi AllService)
        return databaseClient.sql("SELECT site_password_hash FROM agencies WHERE id = " + idAgency)
                .map((row, meta) -> Optional.ofNullable(row.get("site_password_hash", String.class)).orElse(""))
                .one()
                .defaultIfEmpty("")
                .onErrorResume(SiteAccessGate::isUndefinedColumn, e -> Mono.just(""));
    }

    private static boolean isUndefinedColumn(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof R2dbcException r && UNDEFINED_COLUMN.equals(r.getSqlState())) return true;
        }
        return false;
    }

    private static Mono<Viewer> currentViewer() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(Authentication::isAuthenticated)
                .filter(auth -> auth.getPrincipal() instanceof Users)
                .map(auth -> {
                    Users user = (Users) auth.getPrincipal();
                    if (Role.ROLE_SUPERADMIN.name().equals(user.getRole())) return new Viewer(null, true);
                    Long idAgency = user.getId_agency();
                    return new Viewer(idAgency != null && idAgency > 0 ? idAgency : null, false);
                })
                .onErrorResume(e -> Mono.empty())
                .defaultIfEmpty(Viewer.ANONYMOUS);
    }
}
