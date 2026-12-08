package com.modules.authmodule.sso;

import com.modules.authmodule.model.SsoSession;
import com.modules.authmodule.model.User;
import com.modules.authmodule.repository.SsoSessionRepository;
import com.modules.servletconfiguration.security.SsoSessionChecker;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Sessioni dell'accesso con Account Axiom. Il filtro JWT chiede {@link #isActive} a ogni richiesta con un token SSO:
 * l'esito resta in cache 30 s (al massimo 30 s di ritardo su una revoca fatta da un'altra istanza; le revoche di questa
 * istanza svuotano subito la cache). last_seen_at viene aggiornato al massimo ogni 5 minuti.
 */
@Service
public class SsoSessionService implements SsoSessionChecker {
    static final Duration CACHE_TTL = Duration.ofSeconds(30);
    static final Duration TOUCH_EVERY = Duration.ofMinutes(5);
    /** Le righe scadute o revocate restano una settimana (consultabili sul database), poi vengono cancellate. */
    static final Duration KEEP_AFTER_END = Duration.ofDays(7);
    private static final int MAX_CACHE = 10_000;

    private record Cached(boolean active, long userId, String sid, LocalDateTime expiresAt, Instant checkedAt) {
    }

    @Autowired
    private SsoSessionRepository repository;

    private final Clock clock;
    private final ZoneId zone = ZoneId.systemDefault();
    private final Map<Long, Cached> cache = new ConcurrentHashMap<>();

    public SsoSessionService() {
        this.clock = Clock.systemDefaultZone();
    }

    SsoSessionService(SsoSessionRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), zone);
    }

    @Transactional
    public SsoSession create(User user, String sid, String idToken, Instant expiresAt) {
        return repository.save(new SsoSession(user, sid, idToken, now(), LocalDateTime.ofInstant(expiresAt, zone)));
    }

    @Override
    @Transactional
    public boolean isActive(long sessionId, long userId, String sid) {
        Instant nowInstant = clock.instant();
        LocalDateTime now = now();
        Cached c = cache.get(sessionId);
        if (c == null || c.checkedAt().plus(CACHE_TTL).isBefore(nowInstant)) {
            c = repository.findWithUser(sessionId)
                    .map(s -> {
                        if (s.isActive(now) && (s.getLastSeenAt() == null
                                || s.getLastSeenAt().plus(TOUCH_EVERY).isBefore(now))) {
                            repository.touch(s.getId(), now);
                        }
                        return new Cached(s.isActive(now), s.getUser().getId(), s.getSid(), s.getExpiresAt(), nowInstant);
                    })
                    .orElse(new Cached(false, -1, null, now, nowInstant));
            if (cache.size() > MAX_CACHE) {
                cache.clear();
            }
            cache.put(sessionId, c);
        }
        return c.active() && c.userId() == userId && c.sid() != null && c.sid().equals(sid) && c.expiresAt().isAfter(now);
    }

    @Override
    @Transactional
    public boolean extend(long sessionId, Instant newExpiresAt) {
        boolean ok = repository.extend(sessionId, LocalDateTime.ofInstant(newExpiresAt, zone), now()) == 1;
        cache.remove(sessionId);
        return ok;
    }

    @Transactional
    public void revoke(long sessionId) {
        repository.revoke(sessionId, now());
        cache.remove(sessionId);
    }

    /** Back-channel logout: revoca per sid (ed eventualmente sub) o per il solo sub. Restituisce le sessioni revocate. */
    @Transactional
    public int revokeByProvider(String sid, String subject) {
        boolean hasSid = sid != null && !sid.isBlank();
        boolean hasSub = subject != null && !subject.isBlank();
        int n = hasSid && hasSub ? repository.revokeBySidAndSubject(sid, subject, now())
                : hasSid ? repository.revokeBySid(sid, now())
                : hasSub ? repository.revokeBySubject(subject, now()) : 0;
        cache.clear();
        return n;
    }

    @Transactional(readOnly = true)
    public String idToken(long sessionId) {
        return repository.findById(sessionId).map(SsoSession::getIdToken).orElse(null);
    }

    @Scheduled(cron = "0 40 3 * * *", zone = "Europe/Rome")
    @Transactional
    public void purge() {
        repository.deleteOlderThan(now().minus(KEEP_AFTER_END));
    }
}
