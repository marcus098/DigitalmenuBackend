package com.modules.mainapp.entitlement;

import com.modules.authmodule.model.subscription.AppModule;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.io.IOException;
import java.util.Map;

/**
 * Risposta unica per "modulo non incluso nel pacchetto": 403 {error: MODULE_NOT_ACTIVE, module, message}. Prima del
 * gestore generico (Exception), che altrimenti la trasformerebbe in un 500.
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ModuleAccessAdvice {

    static final int STATUS = 403;

    @ExceptionHandler(ModuleNotActiveException.class)
    public ResponseEntity<Map<String, String>> handle(ModuleNotActiveException e) {
        return ResponseEntity.status(STATUS).body(body(e.getModule()));
    }

    static Map<String, String> body(AppModule module) {
        return Map.of(
                "error", ModuleNotActiveException.ERROR_CODE,
                "module", module.name(),
                "message", "Funzione non inclusa nel pacchetto del locale");
    }

    static void write(HttpServletResponse response, AppModule module) throws IOException {
        response.setStatus(STATUS);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"error\":\"" + ModuleNotActiveException.ERROR_CODE + "\",\"module\":\""
                + module.name() + "\",\"message\":\"Funzione non inclusa nel pacchetto del locale\"}");
    }
}
