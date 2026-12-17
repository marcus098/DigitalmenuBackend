package com.modules.webfluxmodule.controllers;

import com.modules.common.siteaccess.SiteAccessToken;
import com.modules.webfluxmodule.models.ListToExport;
import com.modules.webfluxmodule.models.PublicComandDto;
import com.modules.webfluxmodule.models.db.ComandReactive;
import com.modules.webfluxmodule.models.db.Users;
import com.modules.webfluxmodule.services.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.UUID;

@RequestMapping("/api")
@RestController
public class AllController {

    private final AllService allService;
    private final NotificationSinkManager sinkManager;
    private final AgencyService agencyService;
    private final JwtService jwtService;
    private final UserService userService;
    private final SiteAccessGate siteAccessGate;

    public AllController(AllService allService,
                         NotificationSinkManager sinkManager,
                         AgencyService agencyService,
                         JwtService jwtService,
                         UserService userService,
                         SiteAccessGate siteAccessGate) {
        this.allService = allService;
        this.sinkManager = sinkManager;
        this.agencyService = agencyService;
        this.jwtService = jwtService;
        this.userService = userService;
        this.siteAccessGate = siteAccessGate;
    }


    private boolean isTokenValidFor(String token, Users user) {
        try {
            return jwtService.isTokenValid(token, user);
        } catch (Exception e) {
            return false;
        }
    }

    /** Rider (ROLE_DELIVERY): solo lo stream SSE e gli endpoint /api/delivery del main-app, niente dashboard/comande → 403. */
    static final String ROLE_DELIVERY = "ROLE_DELIVERY";

    private Mono<Users> getStaffUser() {
        return getAuthenticatedUser().flatMap(u -> ROLE_DELIVERY.equals(u.getRole())
                ? Mono.<Users>error(new ResponseStatusException(HttpStatus.FORBIDDEN, "Accesso negato"))
                : Mono.just(u));
    }

    private Mono<Users> getAuthenticatedUser() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(Authentication::isAuthenticated)
                .map(auth -> (Users) auth.getPrincipal())
                .onErrorResume(e -> Mono.empty());
    }

    // --------------------------------------------------------------------
    // ------------- ENDPOINT REST STANDARD (INVARIATI) -------------------
    // --------------------------------------------------------------------

    @GetMapping("/dashboard/getAll")
    public Mono<ListToExport> getAllDashboard() {
        return getStaffUser()
                .flatMap(user -> {
                    Long agencyId = user.getId_agency();
                    return allService.getAll(Mono.just(user), agencyId, "", true);
                })
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Utente non autenticato")));
    }

    @GetMapping("/comands/getCompleted/{date}")
    public Flux<ComandReactive> getCompleted(@PathVariable String date) {
        try {
            LocalDate parsedDate = LocalDate.parse(date);
            return getStaffUser()
                    .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Utente non autenticato")))
                    .flatMapMany(user -> allService.getComandsByStatus(true, LocalDateTime.of(parsedDate, LocalTime.MIDNIGHT), user.getId_agency()))
                    .onErrorResume(ResponseStatusException.class, Flux::error)
                    .onErrorResume(e -> !(e instanceof ResponseStatusException), e -> Flux.empty());
        } catch (DateTimeParseException e) {
            return Flux.error(new ResponseStatusException(HttpStatus.BAD_REQUEST, "Formato data non valido. Usa YYYY-MM-DD."));
        }
    }

    @GetMapping("/comands/getDeleted/{date}")
    public Flux<ComandReactive> getDeleted(@PathVariable String date) {
        try {
            LocalDate parsedDate = LocalDate.parse(date);
            return getStaffUser()
                    .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Utente non autenticato")))
                    .flatMapMany(user -> allService.getComandsByStatus(false, LocalDateTime.of(parsedDate, LocalTime.MIDNIGHT), user.getId_agency()))
                    .onErrorResume(ResponseStatusException.class, Flux::error)
                    .onErrorResume(e -> !(e instanceof ResponseStatusException), e -> Flux.empty());
        } catch (DateTimeParseException e) {
            return Flux.error(new ResponseStatusException(HttpStatus.BAD_REQUEST, "Formato data non valido. Usa YYYY-MM-DD."));
        }
    }

    @GetMapping("/comands/table/{tableId}")
    public Flux<ComandReactive> getComandsBySessionId(@PathVariable long tableId) {
        return getStaffUser()
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Utente non autenticato")))
                .flatMapMany(user -> allService.getComandsByTableSessionId(tableId, user.getId_agency()));
    }

    @GetMapping("/public/client/getAll/{localname}")
    public Mono<ResponseEntity<Object>> getAllClient(@PathVariable("localname") String localname,
                                                     @RequestParam(value = "lang", required = false) String lang,
                                                     @RequestHeader(value = SiteAccessToken.HEADER, required = false) String siteAccess) {
        System.out.println(localname);
        // Sito protetto da password: 401 {code: SITE_LOCKED} senza token valido (staff del locale e superadmin passano).
        // Locale inesistente: come prima, ci pensa getAll.
        return agencyService.findByIdAgencyOrNameAndDeleted(null, localname.strip())
                .flatMap(agency -> siteAccessGate.isAllowed(agency, siteAccess))
                .defaultIfEmpty(true)
                .flatMap(allowed -> allowed
                        // ?lang=en: nomi di gruppi e scelte delle varianti già tradotti (il resto lo traduce il client)
                        ? allService.getAll(Mono.empty(), -1L, localname, false, lang).map(list -> ResponseEntity.ok((Object) list))
                        : Mono.just(SiteAccessGate.lockedResponse()));
    }

    // Endpoint pubblici: restituiscono una vista REDATTA della comanda (niente nome/telefono/indirizzo/clientSessionId)

    @GetMapping("/public/orders/{comandId}")
    public Mono<PublicComandDto> getClientOrder(@PathVariable String comandId) {
        return allService.getComandById(comandId)
                .map(PublicComandDto::from)
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "Comanda non trovata")));
    }

    @GetMapping("/public/orders/table/{tableId}")
    public Mono<ResponseEntity<Object>> getClientOrderHistory(
            @PathVariable long tableId,
            @RequestParam String localname,
            @RequestHeader(value = SiteAccessToken.HEADER, required = false) String siteAccess
    ) {
        return agencyService.findByIdAgencyOrNameAndDeleted(null, localname)
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "Ristorante non trovato")))
                .flatMap(agency -> siteAccessGate.isAllowed(agency, siteAccess)
                        .flatMap(allowed -> allowed
                                ? allService.getComandsByTableSessionId(tableId, agency.getId())
                                        .map(PublicComandDto::from)
                                        .collectList()
                                        .map(list -> ResponseEntity.ok((Object) list))
                                : Mono.just(SiteAccessGate.lockedResponse())));
    }


    // --------------------------------------------------------------------
    // ------------- ENDPOINT SSE (SERVER-SENT EVENTS) --------------------
    // --------------------------------------------------------------------

    /**
     * Endpoint per lo streaming di aggiornamenti ad admin autenticati.
     */
    @GetMapping(value = "/auth/admin", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<Map<String, Object>>> streamAuthUpdates(@RequestParam(required = true) String token) {
        // Token in query string perché EventSource non può inviare header: NON loggare mai l'URL di questa
        // richiesta (niente DEBUG su org.springframework.web / reactor.netty, niente access log con query).
        long userId;
        try {
            if (jwtService.isExpired(token)) {
                return Flux.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Token scaduto"));
            }
            userId = jwtService.extractUserID(token);
        } catch (Exception e) {
            // firma non valida / malformato / scaduto (il parser lancia ExpiredJwtException)
            return Flux.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Token non valido"));
        }
        Mono<Users> userMono = userService.loadUserById(userId)
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Utente non valido")));

        return userMono.flatMapMany(user -> {
            if (user == null || user.isDeleted() || !isTokenValidFor(token, user)) {
                return Flux.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "Utente non valido"));
            }

            Long agencyId = user.getId_agency();
            String sessionId = agencyId + "_" + UUID.randomUUID().toString();
            // Registra il client e ottiene il suo sink personale
            Sinks.Many<Map<String, Object>> userSink = sinkManager.register(agencyId, sessionId);

            // Restituisce il flusso e gestisce la disconnessione
            return withHeartbeat(userSink.asFlux())
                    .doOnCancel(() -> sinkManager.unregister(agencyId, sessionId))
                    .doOnTerminate(() -> sinkManager.unregister(agencyId, sessionId));
        });
    }

    /**
     * Endpoint per lo streaming di aggiornamenti a client pubblici (non autenticati).
     * Anche questo endpoint ora usa il pattern register/unregister per coerenza.
     */
    @GetMapping(value = "/public/updates", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<Map<String, Object>>> streamPublicUpdates(
            @RequestParam(required = false) Long idAgency,
            @RequestParam(required = false) String localname
    ) {
        // Trova l'ID dell'agenzia basandosi sui parametri forniti
        return agencyService.findByIdAgencyOrNameAndDeleted(idAgency, localname)
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "Azienda o nome non trovati")))
                .flatMapMany(foundAgencyId -> {
                    // Genera un ID di sessione univoco anche per il client pubblico
                    String sessionId = UUID.randomUUID().toString();

                    // Registra la connessione pubblica e ottiene un sink personale
                    Sinks.Many<Map<String, Object>> publicSink = sinkManager.register(foundAgencyId.getId(), sessionId);

                    // Restituisce il flusso e gestisce la disconnessione
                    return withHeartbeat(publicSink.asFlux())
                            .doOnCancel(() -> sinkManager.unregister(foundAgencyId.getId(), sessionId))
                            .doOnTerminate(() -> sinkManager.unregister(foundAgencyId.getId(), sessionId));
                });
    }

    /** Ogni quanto parte un commento ":ping" sugli stream SSE. */
    private static final Duration HEARTBEAT = Duration.ofSeconds(20);

    /**
     * Aggiunge allo stream un commento SSE subito all'apertura e poi ogni 20 secondi.
     * Senza, la risposta resta vuota finché non arriva un evento: il client non vede la connessione aperta
     * (l'app mostra "aggiornamenti in pausa") e Cloudflare chiude gli stream fermi dopo ~100 secondi.
     * I commenti sono ignorati da EventSource (browser e react-native-sse).
     */
    static Flux<ServerSentEvent<Map<String, Object>>> withHeartbeat(Flux<Map<String, Object>> data) {
        Flux<ServerSentEvent<Map<String, Object>>> events = data.map(d -> ServerSentEvent.builder(d).build());
        Flux<ServerSentEvent<Map<String, Object>>> pings = Flux.interval(Duration.ZERO, HEARTBEAT)
                .map(i -> ServerSentEvent.<Map<String, Object>>builder().comment("ping").build());
        // publish: un solo abbonamento al sink; quando i dati finiscono si fermano anche i ping
        return events.publish(ev -> Flux.merge(ev, pings.takeUntilOther(ev.ignoreElements().then())));
    }
}
