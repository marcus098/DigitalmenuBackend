package com.modules.mainapp.controller;

import com.modules.authmodule.sso.SsoService;
import com.modules.common.logs.errorlog.ErrorLog;
import com.modules.servletconfiguration.security.JwtService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/** Uscita dall'app (sito e DineUp Sala). Richiede il Bearer (SecurityConf). */
@RestController
@RequestMapping("/api/auth")
public class AuthController {
    @Autowired
    private JwtService jwtService;
    @Autowired
    private SsoService ssoService;

    /**
     * {@code {"ssoLogoutUrl": "..."}}: per un accesso con Account Axiom la sessione SSO viene revocata e si restituisce
     * l'URL di logout di Keycloak (che poi torna su /login del sito); null per il login con password.
     */
    @PostMapping("/logout")
    public ResponseEntity<Map<String, Object>> logout(@RequestHeader(value = "Authorization", required = false) String authorization) {
        String ssoLogoutUrl = null;
        if (authorization != null && authorization.startsWith("Bearer ")) {
            try {
                JwtService.SsoClaims sso = jwtService.extractSso(authorization.substring(7));
                if (sso != null) {
                    ssoLogoutUrl = ssoService.localLogout(sso);
                }
            } catch (RuntimeException e) {
                ErrorLog.logger.warn("Logout: sessione SSO non chiusa ({})", e.getClass().getSimpleName());
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ssoLogoutUrl", ssoLogoutUrl);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
