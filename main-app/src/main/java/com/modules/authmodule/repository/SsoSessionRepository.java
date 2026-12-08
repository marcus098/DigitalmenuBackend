package com.modules.authmodule.repository;

import com.modules.authmodule.model.SsoSession;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Optional;

public interface SsoSessionRepository extends JpaRepository<SsoSession, Long> {

    @Query("select s from SsoSession s join fetch s.user where s.id = :id")
    Optional<SsoSession> findWithUser(@Param("id") Long id);

    @Modifying(flushAutomatically = true)
    @Query("update SsoSession s set s.revokedAt = :now where s.id = :id and s.revokedAt is null")
    int revoke(@Param("id") Long id, @Param("now") LocalDateTime now);

    /** Back-channel logout con il solo sid: tutte le sessioni di quella sessione Keycloak. */
    @Modifying(flushAutomatically = true)
    @Query("update SsoSession s set s.revokedAt = :now where s.sid = :sid and s.revokedAt is null")
    int revokeBySid(@Param("sid") String sid, @Param("now") LocalDateTime now);

    /** Back-channel logout con sid e sub: le sessioni di quella sessione Keycloak dell'utente con quel sub. */
    @Modifying(flushAutomatically = true)
    @Query("update SsoSession s set s.revokedAt = :now where s.sid = :sid and s.revokedAt is null "
            + "and s.user.id in (select u.id from User u where u.ssoSubject = :subject)")
    int revokeBySidAndSubject(@Param("sid") String sid, @Param("subject") String subject, @Param("now") LocalDateTime now);

    /** Back-channel logout con il solo sub: tutte le sessioni SSO dell'utente. */
    @Modifying(flushAutomatically = true)
    @Query("update SsoSession s set s.revokedAt = :now where s.revokedAt is null "
            + "and s.user.id in (select u.id from User u where u.ssoSubject = :subject)")
    int revokeBySubject(@Param("subject") String subject, @Param("now") LocalDateTime now);

    @Modifying
    @Query("update SsoSession s set s.lastSeenAt = :now where s.id = :id")
    int touch(@Param("id") Long id, @Param("now") LocalDateTime now);

    /** Rinnovo del JWT: la sessione si allunga solo se è ancora attiva (mai "resuscitata"). */
    @Modifying
    @Query("update SsoSession s set s.expiresAt = :expiresAt where s.id = :id and s.revokedAt is null "
            + "and s.expiresAt > :now and s.expiresAt < :expiresAt")
    int extend(@Param("id") Long id, @Param("expiresAt") LocalDateTime expiresAt, @Param("now") LocalDateTime now);

    @Modifying
    @Query("delete from SsoSession s where s.expiresAt < :before or s.revokedAt < :before")
    int deleteOlderThan(@Param("before") LocalDateTime before);
}
