package com.modules.mainapp.contact;

import com.modules.common.email.EmailService;
import com.modules.common.logs.errorlog.ErrorLog;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.thymeleaf.context.Context;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Gestione degli inviti riservati "Programma Fondatori" (volantini con QR).
 * Valida il codice e invia una notifica email a {@code app.contact.to} quando un utente reale apre la pagina.
 */
@Service
public class FounderInviteService {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");
    /** Cooldown per stessa coppia codice+IP per evitare email duplicate sui refresh. */
    private static final long COOLDOWN_MS = 30 * 60 * 1000L;
    private static final int MAX_CACHE_ENTRIES = 5_000;

    private static final String[] BOT_TOKENS = {
            "bot", "crawler", "spider", "slurp", "facebookexternalhit", "whatsapp",
            "telegrambot", "slackbot", "discordbot", "linkedinbot", "twitterbot",
            "preview", "curl/", "wget/", "python-", "headlesschrome", "lighthouse"
    };

    private final ConcurrentHashMap<String, Long> recentOpens = new ConcurrentHashMap<>();

    @Value("${app.contact.to:}")
    private String contactTo;

    @Value("${app.founder-invite.codes:FOUNDER-BS-A0,FOUDER-BS-A0}")
    private String configuredCodes;

    @Autowired
    private EmailService emailService;

    public String normalizeCode(String raw) {
        if (raw == null) return "";
        return raw.trim().toUpperCase(Locale.ROOT);
    }

    public boolean isValidCode(String raw) {
        String code = normalizeCode(raw);
        if (code.isEmpty() || code.length() > 40) return false;
        Set<String> allowed = Arrays.stream(configuredCodes.split(","))
                .map(s -> s.trim().toUpperCase(Locale.ROOT))
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());
        return allowed.contains(code);
    }

    /**
     * Registra l'apertura della pagina invito e invia la notifica email in modo asincrono,
     * filtrando bot/anteprime e deduplicando i refresh dallo stesso IP.
     */
    public void notifyOpen(String normalizedCode, String remoteAddr, String userAgent, String referer) {
        String ua = userAgent == null ? "" : userAgent.trim();
        if (isBot(ua)) {
            ErrorLog.logger.info("FOUNDER_INVITE: apertura da bot ignorata (code={}, ua={})", normalizedCode, truncate(ua, 120));
            return;
        }

        long now = System.currentTimeMillis();
        String key = normalizedCode + ":" + (remoteAddr == null ? "unknown" : remoteAddr);
        Long last = recentOpens.get(key);
        if (last != null && (now - last) < COOLDOWN_MS) {
            return;
        }
        if (recentOpens.size() > MAX_CACHE_ENTRIES) {
            recentOpens.entrySet().removeIf(e -> (now - e.getValue()) >= COOLDOWN_MS);
        }
        recentOpens.put(key, now);

        ErrorLog.logger.info("FOUNDER_INVITE: pagina aperta (code={}, device={}, ip={})",
                normalizedCode, detectDevice(ua), remoteAddr);

        if (contactTo == null || contactTo.isBlank()) {
            ErrorLog.logger.warn("FOUNDER_INVITE: app.contact.to non configurato, notifica email saltata");
            return;
        }

        String to = contactTo.trim();
        String openedAt = ZonedDateTime.now(ZoneId.of("Europe/Rome")).format(TS);
        String device = detectDevice(ua);
        String safeUa = ua.isEmpty() ? "—" : truncate(ua, 300);
        String safeRef = (referer == null || referer.isBlank()) ? "Scansione diretta / QR" : truncate(referer.trim(), 300);

        CompletableFuture.runAsync(() -> {
            Context ctx = new Context();
            ctx.setVariable("code", normalizedCode);
            ctx.setVariable("openedAt", openedAt);
            ctx.setVariable("device", device);
            ctx.setVariable("remoteAddr", remoteAddr == null ? "—" : remoteAddr);
            ctx.setVariable("userAgent", safeUa);
            ctx.setVariable("referer", safeRef);

            String subject = "Volantino DineUp aperto: " + normalizedCode + " (" + device + ")";
            emailService.sendEmail(to, subject, "FounderInviteOpened", ctx);
        });
    }

    private static boolean isBot(String ua) {
        if (ua.isEmpty()) return true;
        String lower = ua.toLowerCase(Locale.ROOT);
        for (String token : BOT_TOKENS) {
            if (lower.contains(token)) return true;
        }
        return false;
    }

    private static String detectDevice(String ua) {
        String lower = ua.toLowerCase(Locale.ROOT);
        if (lower.contains("iphone")) return "iPhone";
        if (lower.contains("ipad")) return "iPad";
        if (lower.contains("android")) return "Android";
        if (lower.contains("macintosh") || lower.contains("mac os")) return "Mac";
        if (lower.contains("windows")) return "Windows";
        if (lower.contains("linux")) return "Linux";
        return "Dispositivo sconosciuto";
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
