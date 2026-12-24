package com.modules.mainapp.entitlement;

import com.modules.authmodule.model.subscription.AppModule;
import com.modules.authmodule.model.subscription.Entitlements;
import com.modules.servletconfiguration.model.CustomUserDetails;
import com.modules.servletconfiguration.security.AuthenticatedUserProvider;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import java.util.Map;
import java.util.Optional;

/**
 * Blocca con 403 MODULE_NOT_ACTIVE gli endpoint dei moduli che il pacchetto del locale non include.
 * Il locale è quello dell'utente autenticato; per gli endpoint pubblici quello del {localname} nel percorso o nel
 * parametro. Gli endpoint pubblici che conoscono solo tavolo o sessione fanno il controllo nel controller.
 */
@Component
public class ModuleAccessInterceptor implements HandlerInterceptor {

    @Autowired
    private EntitlementService entitlementService;
    @Autowired
    private AuthenticatedUserProvider authUserProvider;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) return true;
        String path = request.getRequestURI().substring(request.getContextPath().length());
        AppModule[] required = ModuleAccessRules.required(path);
        if (required == null) return true;

        Optional<Entitlements> entitlements = resolve(request, path);
        // locale non determinabile qui (o inesistente): decide l'endpoint
        if (entitlements.isEmpty() || entitlements.get().hasAny(required)) return true;

        ModuleAccessAdvice.write(response, required[0]);
        return false;
    }

    private Optional<Entitlements> resolve(HttpServletRequest request, String path) {
        if (path.startsWith("/api/public/")) {
            String localname = null;
            Object vars = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
            if (vars instanceof Map<?, ?> map && map.get("localname") != null) {
                localname = map.get("localname").toString();
            }
            if (localname == null) localname = request.getParameter("localname");
            return entitlementService.forLocalname(localname);
        }
        CustomUserDetails details = authUserProvider.getCurrentDetails();
        if (details == null) return Optional.empty();
        long idAgency = authUserProvider.getAuthenticatedUser().getIdAgency();
        return idAgency > 0 ? entitlementService.forStaffOf(idAgency) : Optional.empty();
    }
}
