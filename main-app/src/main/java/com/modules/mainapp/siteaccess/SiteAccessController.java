package com.modules.mainapp.siteaccess;

import com.modules.servletconfiguration.security.AuthenticatedUserProvider;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/**
 * Sito protetto da password.
 * <pre>
 *  POST   /api/public/site-access/{localname}  {password}  → {token, expiresAt}   (pubblico, max 10 tentativi / 10 min)
 *  GET    /api/site-access/password                         → {protected}         (titolare)
 *  PUT    /api/site-access/password            {password}  → {protected: true}   (titolare)
 *  DELETE /api/site-access/password                         → {protected: false}  (titolare)
 *  POST   /api/site-access/preview/{localname}             → {token, expiresAt}   (titolare, camerieri o superadmin)
 * </pre>
 * Le stesse impostazioni per qualsiasi locale sono in SuperadminController (/api/superadmin/agencies/{id}/site-password).
 * Errori: {code?, message}.
 */
@RestController
public class SiteAccessController {

    private final SiteAccessService siteAccessService;
    private final AuthenticatedUserProvider authUserProvider;

    public SiteAccessController(SiteAccessService siteAccessService, AuthenticatedUserProvider authUserProvider) {
        this.siteAccessService = siteAccessService;
        this.authUserProvider = authUserProvider;
    }

    @PostMapping("/api/public/site-access/{localname}")
    public ResponseEntity<?> unlock(@PathVariable String localname,
                                    @RequestBody(required = false) Map<String, String> body,
                                    HttpServletRequest request) {
        try {
            String password = body != null ? body.get("password") : null;
            // X-Forwarded-For è impostabile dal client: dietro proxy getRemoteAddr() è già l'IP reale
            return siteAccessService.unlock(localname, password, request.getRemoteAddr())
                    .<ResponseEntity<?>>map(r -> ResponseEntity.ok(Map.of(
                            "token", r.token(),
                            "expiresAt", r.expiresAt().toString())))
                    .orElseGet(() -> ResponseEntity.status(401).body(Map.of(
                            "code", "WRONG_PASSWORD",
                            "message", "Password non corretta")));
        } catch (ResponseStatusException e) {
            return error(e);
        }
    }

    @PostMapping("/api/site-access/preview/{localname}")
    // Non i rider: usano solo le consegne, il sito del locale non serve
    @PreAuthorize("hasAnyRole('ROLE_ADMIN','ROLE_WAITER','ROLE_SUPERADMIN')")
    public ResponseEntity<?> preview(@PathVariable String localname) {
        try {
            SiteAccessService.UnlockResult r = siteAccessService.previewToken(localname);
            return ResponseEntity.ok(Map.of("token", r.token(), "expiresAt", r.expiresAt().toString()));
        } catch (ResponseStatusException e) {
            return error(e);
        }
    }

    @GetMapping("/api/site-access/password")
    @PreAuthorize("hasRole('ROLE_ADMIN')")
    public ResponseEntity<?> status() {
        try {
            return ResponseEntity.ok(Map.of("protected", siteAccessService.isProtected(authUserProvider.getAgencyId())));
        } catch (ResponseStatusException e) {
            return error(e);
        }
    }

    @PutMapping("/api/site-access/password")
    @PreAuthorize("hasRole('ROLE_ADMIN')")
    public ResponseEntity<?> set(@RequestBody(required = false) Map<String, String> body) {
        try {
            siteAccessService.setPassword(authUserProvider.getAgencyId(), body != null ? body.get("password") : null);
            return ResponseEntity.ok(Map.of("protected", true));
        } catch (ResponseStatusException e) {
            return error(e);
        }
    }

    @DeleteMapping("/api/site-access/password")
    @PreAuthorize("hasRole('ROLE_ADMIN')")
    public ResponseEntity<?> clear() {
        try {
            siteAccessService.clearPassword(authUserProvider.getAgencyId());
            return ResponseEntity.ok(Map.of("protected", false));
        } catch (ResponseStatusException e) {
            return error(e);
        }
    }

    private static ResponseEntity<?> error(ResponseStatusException e) {
        String message = e.getReason() != null ? e.getReason() : "Errore";
        if (e.getStatusCode().value() == 429) {
            return ResponseEntity.status(429).body(Map.of("code", "TOO_MANY_ATTEMPTS", "message", message));
        }
        return ResponseEntity.status(e.getStatusCode()).body(Map.of("message", message));
    }
}
