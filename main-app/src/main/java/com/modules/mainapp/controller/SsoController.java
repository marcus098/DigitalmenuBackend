package com.modules.mainapp.controller;

import com.modules.authmodule.request.SsoExchangeRequest;
import com.modules.authmodule.sso.SsoService;
import com.modules.common.responses.AuthResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * Accesso con "Account Axiom" (Keycloak) per il sito e per l'app DineUp Sala. Con l'SSO spento tutti gli endpoint
 * rispondono 404, tranne /config ({@code enabled: false}). Contratto in docs/SSO.md.
 */
@RestController
@RequestMapping("/api/auth/public/sso")
public class SsoController {
    @Autowired
    private SsoService ssoService;

    /** {@code {"enabled": true|false}}, sempre 200. */
    @GetMapping("/config")
    public ResponseEntity<Map<String, Object>> config() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("enabled", ssoService.enabled()));
    }

    /** 302 verso la pagina di login di Keycloak ({@code silent=1}: prompt=none, nessuna interazione). */
    @GetMapping("/login")
    public ResponseEntity<Void> login(@RequestParam(required = false) String client,
                                      @RequestParam(required = false) String from,
                                      @RequestParam(required = false, defaultValue = "0") String silent,
                                      HttpServletRequest request, HttpServletResponse response) {
        boolean isSilent = "1".equals(silent) || "true".equalsIgnoreCase(silent);
        return redirect(ssoService.startLogin(SsoService.Client.parse(client), from, isSilent, request, response));
    }

    /** Ritorno da Keycloak: 302 verso il sito (/sso/callback o /login) o l'app (dineupsala://sso). */
    @GetMapping("/callback")
    public ResponseEntity<Void> callback(@RequestParam(required = false) String code,
                                         @RequestParam(required = false) String state,
                                         @RequestParam(required = false) String error,
                                         HttpServletRequest request, HttpServletResponse response) {
        return redirect(ssoService.callback(code, state, error, request, response));
    }

    /** Codice monouso del callback → stessa risposta (e stesso status HTTP) di POST /api/login. */
    @PostMapping("/exchange")
    public ResponseEntity<?> exchange(@RequestBody(required = false) SsoExchangeRequest body) {
        try {
            AuthResponse auth = ssoService.exchange(body == null ? null : body.getCode());
            return ResponseEntity.status(auth == null ? 400 : 200).cacheControl(CacheControl.noStore()).body(auth);
        } catch (SsoService.InvalidCodeException e) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(e.getMessage());
        }
    }

    /** OIDC Back-Channel Logout chiamato da Keycloak (form logout_token): 200 se valido, 400 altrimenti. */
    @PostMapping(value = "/backchannel-logout", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<?> backchannelLogout(@RequestParam(name = "logout_token", required = false) String logoutToken) {
        try {
            ssoService.backchannelLogout(logoutToken);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).build();
        } catch (SsoService.InvalidCodeException e) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(e.getMessage());
        }
    }

    private static ResponseEntity<Void> redirect(String url) {
        return ResponseEntity.status(HttpStatus.FOUND)
                .header(HttpHeaders.LOCATION, url)
                .cacheControl(CacheControl.noStore())
                .build();
    }
}
