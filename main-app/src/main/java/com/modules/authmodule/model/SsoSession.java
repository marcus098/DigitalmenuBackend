package com.modules.authmodule.model;

import jakarta.persistence.*;

import java.time.LocalDateTime;

/**
 * Sessione aperta con l'accesso "Account Axiom" (SSO). Il JWT dell'app ne porta l'id (claim {@code sso_session}) e il
 * sid di Keycloak (claim {@code sso_sid}): vale solo finché la riga non è revocata né scaduta.
 */
@Entity
@Table(name = "sso_session", indexes = {
        @Index(name = "idx_sso_session_sid", columnList = "sid"),
        @Index(name = "idx_sso_session_user", columnList = "user_id")
})
public class SsoSession {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    /** "sid" della sessione Keycloak (o un valore locale se il provider non lo invia). */
    @Column(nullable = false)
    private String sid;

    /** Ultimo ID token del provider, solo per l'id_token_hint del logout. Dato sensibile: mai nei log. */
    @Column(name = "id_token", columnDefinition = "TEXT")
    private String idToken;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "last_seen_at")
    private LocalDateTime lastSeenAt;

    @Column(name = "revoked_at")
    private LocalDateTime revokedAt;

    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;

    public SsoSession() {
    }

    public SsoSession(User user, String sid, String idToken, LocalDateTime now, LocalDateTime expiresAt) {
        this.user = user;
        this.sid = sid;
        this.idToken = idToken;
        this.createdAt = now;
        this.lastSeenAt = now;
        this.expiresAt = expiresAt;
    }

    public boolean isActive(LocalDateTime now) {
        return revokedAt == null && expiresAt.isAfter(now);
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public User getUser() {
        return user;
    }

    public String getSid() {
        return sid;
    }

    public String getIdToken() {
        return idToken;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public LocalDateTime getLastSeenAt() {
        return lastSeenAt;
    }

    public LocalDateTime getRevokedAt() {
        return revokedAt;
    }

    public void setRevokedAt(LocalDateTime revokedAt) {
        this.revokedAt = revokedAt;
    }

    public LocalDateTime getExpiresAt() {
        return expiresAt;
    }

    @Override
    public String toString() {
        return "SsoSession{id=" + id + ", revokedAt=" + revokedAt + ", expiresAt=" + expiresAt + '}';
    }
}
