package com.modules.servletconfiguration.security;

import com.axiomgroup.auth.jwt.AxiomJwtService;
import com.modules.common.dto.UserDto;
import io.jsonwebtoken.Claims;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Token JWT dell'applicazione, firmati e verificati da {@link AxiomJwtService} (axiom-auth-starter).
 * <p>
 * Formato invariato rispetto a prima della migrazione, così i token già emessi restano validi (e quelli nuovi sono
 * leggibili anche dalla versione precedente e da webflux): chiave {@code jwt.application.key}, firma HS256
 * ({@code axiom.auth.jwt.force-hs256=true}), subject = USERNAME, claim {@code email} e {@code id}, più
 * {@code imp}/{@code impBy}/{@code impByEmail} per l'impersonazione. Nessun claim "roles"/"role"/"tv"
 * (vedi LegacyPropertiesEnvironmentPostProcessor in common). I token dell'accesso con Account Axiom hanno in più
 * {@code sso_session} e {@code sso_sid}: valgono solo finché la sessione SSO non è revocata (JwtRequestFilter).
 */
@Service
public class JwtService {

    /** Claim dei token di impersonazione (superadmin che entra come un locale). */
    public static final String CLAIM_IMP = "imp";
    public static final String CLAIM_IMP_BY = "impBy";
    public static final String CLAIM_IMP_BY_EMAIL = "impByEmail";
    /** Durata fissa dei token di impersonazione: mai rinnovati da /api/user/check. */
    public static final long IMPERSONATION_EXPIRATION_MS = 60L * 60 * 1000;

    /** Claim dei token dell'accesso con Account Axiom: id della riga sso_session e "sid" della sessione Keycloak. */
    public static final String CLAIM_SSO_SESSION = "sso_session";
    public static final String CLAIM_SSO_SID = "sso_sid";

    /** Sessione SSO a cui è legato un token. */
    public record SsoClaims(long sessionId, String sid) {
    }

    /** Nessun ruolo nel token: il ruolo si legge dal database a ogni richiesta. */
    private static final List<String> NO_ROLES = List.of();
    /** La versione del token non è usata da questo progetto (claim "tv" non emesso). */
    private static final int NO_TOKEN_VERSION = 0;

    private final AxiomJwtService axiomJwtService;
    private final long jwtExpiration;
    private final long jwtExpirationCheck;

    public JwtService(AxiomJwtService axiomJwtService,
                      @Value("${jwt.application.jwt_expiration}") long jwtExpiration,
                      @Value("${jwt.application.jwt_expiration_check}") long jwtExpirationCheck) {
        this.axiomJwtService = axiomJwtService;
        this.jwtExpiration = jwtExpiration;
        this.jwtExpirationCheck = jwtExpirationCheck;
    }

    public String generateToken(UserDto user) {
        return generateToken(user, baseClaims(user));
    }

    private static Map<String, Object> baseClaims(UserDto user) {
        Map<String, Object> extra = new HashMap<>();
        extra.put("email", user.getEmail());
        extra.put("id", user.getId());
        return extra;
    }

    /**
     * Token per l'utente {@code user} (admin del locale) emesso da un superadmin: stessi claim del login
     * (email, id, subject=username, quindi valido anche per webflux/SSE) + imp/impBy/impByEmail, scadenza 60 minuti.
     */
    public String generateImpersonationToken(UserDto user, long superadminId, String superadminEmail) {
        Map<String, Object> extra = baseClaims(user);
        extra.put(CLAIM_IMP, true);
        extra.put(CLAIM_IMP_BY, superadminId);
        extra.put(CLAIM_IMP_BY_EMAIL, superadminEmail);
        return builToken(user, extra, IMPERSONATION_EXPIRATION_MS);
    }

    /** Token dell'accesso con Account Axiom: stessi claim del login con password più la sessione SSO. */
    public String generateSsoToken(UserDto user, SsoClaims sso) {
        Map<String, Object> extra = baseClaims(user);
        extra.put(CLAIM_SSO_SESSION, sso.sessionId());
        extra.put(CLAIM_SSO_SID, sso.sid());
        return generateToken(user, extra);
    }

    /** Sessione SSO dei claim, o null per i token del login con password (e dell'impersonazione). */
    public static SsoClaims ssoClaims(Claims claims) {
        if (claims == null) {
            return null;
        }
        Object session = claims.get(CLAIM_SSO_SESSION);
        Object sid = claims.get(CLAIM_SSO_SID);
        if (!(session instanceof Number n) || sid == null || sid.toString().isBlank()) {
            return null;
        }
        return new SsoClaims(n.longValue(), sid.toString());
    }

    /** Sessione SSO del token (firma e scadenza verificate), o null se il token non è di un accesso SSO. */
    public SsoClaims extractSso(String token) {
        return ssoClaims(extractAll(token));
    }

    public static boolean isImpersonation(Claims claims) {
        return claims != null && Boolean.TRUE.equals(claims.get(CLAIM_IMP));
    }

    /** id del superadmin che ha emesso il token di impersonazione, null se assente/non numerico. */
    public static Long impersonatedBy(Claims claims) {
        Object v = claims == null ? null : claims.get(CLAIM_IMP_BY);
        return v instanceof Number n ? n.longValue() : null;
    }

    public static String impersonatedByEmail(Claims claims) {
        Object v = claims == null ? null : claims.get(CLAIM_IMP_BY_EMAIL);
        return v != null ? v.toString() : null;
    }

    public String generateToken(UserDto user, Map<String, Object> extra) {
        return builToken(user, extra, jwtExpiration);
    }

    public String builToken(UserDto user, Map<String, Object> extra, long expiration) {
        return axiomJwtService.generateToken(user.getUsername(), NO_ROLES, NO_TOKEN_VERSION, extra,
                new Date(System.currentTimeMillis() + expiration));
    }

    public String extractUsername(String token) {
        return axiomJwtService.extractSubject(token);
    }

    public String extractEmail(String token) {
        return extractAll(token).get("email").toString();
    }

    public Long extractUserID(String token) {
        Object id = extractAll(token).get("id");
        if (id instanceof Integer) {
            return ((Integer) id).longValue();
        } else if (id instanceof Long) {
            return (Long) id;
        } else {
            throw new IllegalArgumentException("ID is not of type Integer or Long");
        }
    }

    public <T> T extractClaim(String token, Function<Claims, T> resolver) {
        return axiomJwtService.extractClaim(token, resolver);
    }

    /** Tutti i claim (firma e scadenza verificate: token scaduti o manomessi lanciano un'eccezione JJWT). */
    public Claims extractAll(String token) {
        return axiomJwtService.extractClaim(token, Function.identity());
    }

    public Date extractExpiration(String token) {
        return axiomJwtService.extractExpiration(token);
    }

    public boolean isTokenValid(String token, UserDto user) {
        String username = extractUsername(token);
        return username.equals(user.getUsername()) && !isExpired(token);
    }

    public boolean isExpired(String token) {
        return extractExpiration(token).before(new Date());
    }

    /** True se il token scade entro {@code jwt.application.jwt_expiration_check} ms (rinnovo da /api/user/check). */
    public boolean isTokenExpiringSoon(String token) {
        long timeToExpire = extractExpiration(token).getTime() - System.currentTimeMillis();
        return timeToExpire < jwtExpirationCheck;
    }

}
