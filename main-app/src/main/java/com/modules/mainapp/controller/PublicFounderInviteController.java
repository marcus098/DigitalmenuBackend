package com.modules.mainapp.controller;

import com.modules.mainapp.config.IpRateLimiter;
import com.modules.mainapp.contact.FounderInviteService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * Verifica codice invito "Programma Fondatori" (volantini QR) e notifica apertura via email.
 * Pubblico: coperto da /api/public/** in SecurityConf.
 */
@RequestMapping("/api/public/founder-invite")
@RestController
public class PublicFounderInviteController {

    private static final int MAX_REQUESTS = 30;
    private static final long WINDOW_MS = 60 * 60 * 1000L; // 1 ora

    @Autowired
    private FounderInviteService founderInviteService;

    @Autowired
    private IpRateLimiter rateLimiter;

    @PostMapping("/open")
    public ResponseEntity<?> open(@RequestBody(required = false) Map<String, String> body, HttpServletRequest httpRequest) {
        String ip = httpRequest.getRemoteAddr();
        if (!rateLimiter.isAllowed("founder-invite:" + ip, MAX_REQUESTS, WINDOW_MS)) {
            return ResponseEntity.status(429).body(Map.of("valid", false, "message", "Troppe richieste. Riprova più tardi."));
        }

        String rawCode = body != null ? body.get("code") : null;
        if (!founderInviteService.isValidCode(rawCode)) {
            return ResponseEntity.status(404).body(Map.of("valid", false));
        }

        String code = founderInviteService.normalizeCode(rawCode);
        String ua = httpRequest.getHeader("User-Agent");
        String referer = httpRequest.getHeader("Referer");
        founderInviteService.notifyOpen(code, ip, ua, referer);

        return ResponseEntity.ok(Map.of("valid", true, "code", code));
    }
}
