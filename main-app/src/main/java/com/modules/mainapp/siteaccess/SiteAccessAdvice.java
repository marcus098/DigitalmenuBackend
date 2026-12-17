package com.modules.mainapp.siteaccess;

import com.modules.common.siteaccess.SiteAccessRules;
import com.modules.common.siteaccess.SiteAccessToken;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.io.IOException;
import java.util.Map;

/** Risposta unica per il sito bloccato: 401 {code: SITE_LOCKED, message}. Prima del gestore generico (Exception). */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class SiteAccessAdvice {

    static final int STATUS = 401;

    @ExceptionHandler(SiteLockedException.class)
    public ResponseEntity<Map<String, String>> handle(SiteLockedException e) {
        return ResponseEntity.status(STATUS).body(Map.of(
                "code", SiteAccessToken.LOCKED_CODE,
                "message", e.getMessage()));
    }

    static void write(HttpServletResponse response) throws IOException {
        response.setStatus(STATUS);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(SiteAccessRules.lockedJson());
    }
}
