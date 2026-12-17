package com.modules.mainapp.siteaccess;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import java.util.List;
import java.util.Map;

/**
 * Sito protetto da password: blocca con 401 SITE_LOCKED gli endpoint pubblici di un locale protetto
 * (menu tradotto, moduli attivi, domicilio, asporto, pagamenti, prenotazioni, ordini...) se manca un token valido.
 * Il locale è quello di {localname} / {local} nel percorso o del parametro localname, come in ModuleAccessInterceptor.
 * Gli endpoint che conoscono il locale solo dal corpo o dal tavolo chiamano direttamente SiteAccessService.
 */
@Component
public class SiteAccessInterceptor implements HandlerInterceptor {

    /** Sblocco stesso, risoluzione del sottodominio e chiamate non legate al contenuto del locale. */
    static final List<String> EXCLUDED = List.of(
            "/api/public/site-access/",
            "/api/public/venue-host/",
            "/api/public/contact",
            "/api/public/founder-invite");

    private final SiteAccessService siteAccessService;

    public SiteAccessInterceptor(SiteAccessService siteAccessService) {
        this.siteAccessService = siteAccessService;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) return true;
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (!isGated(path)) return true;
        try {
            siteAccessService.assertForLocalname(localname(request), request);
            return true;
        } catch (SiteLockedException e) {
            SiteAccessAdvice.write(response);
            return false;
        }
    }

    static boolean isGated(String path) {
        if (!path.startsWith("/api/public/")) return false;
        for (String excluded : EXCLUDED) {
            if (path.startsWith(excluded)) return false;
        }
        return true;
    }

    private static String localname(HttpServletRequest request) {
        Object vars = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        if (vars instanceof Map<?, ?> map) {
            if (map.get("localname") != null) return map.get("localname").toString();
            if (map.get("local") != null) return map.get("local").toString();
        }
        return request.getParameter("localname");
    }
}
