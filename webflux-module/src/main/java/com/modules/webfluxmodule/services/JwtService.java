package com.modules.webfluxmodule.services;

import com.axiomgroup.auth.jwt.AxiomJwtService;
import com.modules.webfluxmodule.models.db.Users;
import io.jsonwebtoken.Claims;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Service;

import java.util.Date;
import java.util.function.Function;

/**
 * Verifica dei token JWT emessi da main-app (stessa chiave {@code jwt.application.key}), tramite
 * {@link AxiomJwtService} (axiom-auth-starter). Subject = username, claim {@code email} e {@code id}.
 */
@Service
public class JwtService {

    private final AxiomJwtService axiomJwtService;
    private final long jwtExpirationCheck;

    public JwtService(AxiomJwtService axiomJwtService,
                      @Value("${jwt.application.jwt_expiration}") long jwtExpiration,
                      @Value("${jwt.application.jwt_expiration_check}") long jwtExpirationCheck) {
        this.axiomJwtService = axiomJwtService;
        this.jwtExpirationCheck = jwtExpirationCheck;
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

    public Claims extractAll(String token) {
        return axiomJwtService.extractClaim(token, Function.identity());
    }

    public Date extractExpiration(String token) {
        return axiomJwtService.extractExpiration(token);
    }

    public boolean isTokenValid(String token, UserDetails userDetails) {
        String username = extractUsername(token);
        return username.equals(userDetails.getUsername()) && !isExpired(token);
    }

    public boolean isTokenValid(String token, Users user) {
        String username = extractUsername(token);
        return username.equals(user.getUsername()) && !isExpired(token);
    }

    public boolean isExpired(String token) {
        return extractExpiration(token).before(new Date());
    }

    public boolean isTokenExpiringSoon(String token) {
        long timeToExpire = extractExpiration(token).getTime() - System.currentTimeMillis();
        return timeToExpire < jwtExpirationCheck;
    }
}
