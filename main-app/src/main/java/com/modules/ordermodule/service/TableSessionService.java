package com.modules.ordermodule.service;

import com.modules.ordermodule.exception.OrderRejectedException;

import com.modules.authmodule.repository.UserRepository;
import com.modules.common.dto.TableDto;
import com.modules.common.finders.TableUtils;
import com.modules.common.logs.errorlog.ErrorLog;
import com.modules.common.model.Comand;
import com.modules.common.model.ComandHistoryEntry;
import com.modules.common.model.Order;
import com.modules.common.model.enums.ComandStatus;
import com.modules.common.model.enums.ComandWaiterType;
import com.modules.common.model.enums.SessionStatus;
import com.modules.mainapp.config.IpRateLimiter;
import com.modules.ordermodule.kafka.TableSessionUpdateProducer;
import com.modules.ordermodule.model.ComandFromWaiterJpa;
import com.modules.ordermodule.model.TableSessionJpa;
import com.modules.ordermodule.repository.MongoComandRepository;
import com.modules.ordermodule.repository.TableSessionRepository;
import com.modules.ordermodule.request.AddComandOrder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DuplicateKeyException;
import com.modules.pushmodule.service.StaffPushNotifier;
import com.modules.tablemodule.service.TableComandCloser;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.index.PartialIndexFilter;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/*
 * NB: niente @Transactional. MongoDB è standalone (non replica set, nessun MongoTransactionManager):
 * le annotazioni aprivano solo una transazione JPA che non proteggeva le scritture Mongo.
 * La concorrenza è gestita da: indice unico parziale (tableId, status=OPEN) per openSession e
 * blocchi synchronized per-sessione (validi solo su singola istanza) per join/ready/submit.
 */
@Service
public class TableSessionService {

    private static final Logger log = LoggerFactory.getLogger(TableSessionService.class);

    private static final String ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern CODE_PATTERN = Pattern.compile("^[A-Z0-9]{4}$");
    private static final int JOIN_MAX_ATTEMPTS = 10;
    private static final long JOIN_WINDOW_MS = 5 * 60 * 1000L;
    static final String OPEN_SESSION_INDEX = "uniq_open_session_per_table";

    @Autowired
    private TableSessionRepository tableSessionRepository;
    @Autowired
    private MongoComandRepository mongoComandRepository;
    @Autowired
    private TableUtils tableUtils;
    @Autowired
    private OrderComandService orderComandService;
    @Autowired
    private TableSessionUpdateProducer tableSessionUpdateProducer;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private IpRateLimiter rateLimiter;
    @Autowired
    private MongoTemplate mongoTemplate;
    @Autowired(required = false)
    private StaffPushNotifier staffPushNotifier;
    @Autowired(required = false)
    private TableComandCloser tableComandCloser;

    /** Garantisce al massimo UNA sessione OPEN per tavolo, anche con più istanze/richieste concorrenti. */
    @EventListener(ApplicationReadyEvent.class)
    public void ensureOpenSessionIndex() {
        try {
            mongoTemplate.indexOps(TableSessionJpa.class).ensureIndex(new Index()
                    // (tableId, status) e non solo tableId: evita conflitti con l'indice @Indexed già esistente su tableId
                    .on("tableId", Sort.Direction.ASC)
                    .on("status", Sort.Direction.ASC)
                    .unique()
                    .partial(PartialIndexFilter.of(Criteria.where("status").is(SessionStatus.OPEN.name())))
                    .named(OPEN_SESSION_INDEX));
        } catch (Exception e) {
            // es. sessioni OPEN duplicate già presenti: va sistemato a mano, ma non blocchiamo l'avvio
            ErrorLog.logger.error("Impossibile creare l'indice " + OPEN_SESSION_INDEX + " su table_sessions", e);
        }
    }

    // =====================================================================
    // ============================= LOOKUP ================================
    // =====================================================================

    public Map<String, Object> getPublicTableInfo(long tableId, String localname) {
        Long agencyId = resolveAgencyByLocalname(localname);
        if (agencyId == null) return null;
        Optional<TableDto> tableOpt = tableUtils.findByIdAndIdAgencyAndDeleted(tableId, agencyId);
        if (tableOpt.isEmpty()) return null;
        TableDto table = tableOpt.get();

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("tableId", table.getId());
        resp.put("tableName", table.getName());

        Optional<TableSessionJpa> sessionOpt = tableSessionRepository
                .findByTableIdAndStatus(tableId, SessionStatus.OPEN);

        if (sessionOpt.isEmpty()) {
            resp.put("busy", false);
            return resp;
        }
        TableSessionJpa session = sessionOpt.get();
        resp.put("busy", true);
        resp.put("seats", session.getSeats());
        resp.put("joinable", session.getClients().size() < session.getSeats());
        resp.put("connectedCount", session.getClients().size());
        // Il FE usa sessionId per verificare se la sessione salvata in locale è ancora quella attiva.
        // Conoscere il sessionId non basta: state/ready/submit richiedono un clientSessionId che abbia fatto join.
        resp.put("sessionId", session.getId());
        return resp;
    }

    // =====================================================================
    // ============================== JOIN =================================
    // =====================================================================

    public Map<String, Object> join(long tableId, String code, String localname, String clientSessionId) {
        if (clientSessionId == null || clientSessionId.isBlank()) {
            return errorResp(400, "INVALID_PAYLOAD");
        }
        // Anti brute-force del codice a 4 caratteri: max 10 tentativi / 5 minuti per IP+tavolo.
        if (!rateLimiter.isAllowed("join:" + currentClientIp() + ":" + tableId, JOIN_MAX_ATTEMPTS, JOIN_WINDOW_MS)) {
            return errorResp(429, "TOO_MANY_ATTEMPTS");
        }
        if (code == null || !CODE_PATTERN.matcher(code.toUpperCase(Locale.ROOT)).matches()) {
            return errorResp(401, "INVALID_CODE");
        }
        Long agencyId = resolveAgencyByLocalname(localname);
        if (agencyId == null) return errorResp(404, "TABLE_NOT_FOUND");
        Optional<TableDto> tableOpt = tableUtils.findByIdAndIdAgencyAndDeleted(tableId, agencyId);
        if (tableOpt.isEmpty()) return errorResp(404, "TABLE_NOT_FOUND");

        Optional<TableSessionJpa> sessionOpt = tableSessionRepository
                .findByTableIdAndStatus(tableId, SessionStatus.OPEN);
        if (sessionOpt.isEmpty()) return errorResp(409, "TABLE_NOT_OPEN");
        TableSessionJpa session = sessionOpt.get();

        String normalized = code.toUpperCase(Locale.ROOT);
        if (!constantTimeEquals(normalized, session.getAccessCode())) {
            return errorResp(401, "INVALID_CODE");
        }

        synchronized (session.getId().intern()) {
            // re-load inside lock
            TableSessionJpa fresh = tableSessionRepository.findById(session.getId()).orElse(session);
            Optional<TableSessionJpa.SessionClient> existing = fresh.getClients().stream()
                    .filter(c -> clientSessionId.equals(c.getClientSessionId()))
                    .findFirst();

            if (existing.isEmpty()) {
                if (fresh.getClients().size() >= fresh.getSeats()) {
                    return errorResp(409, "TABLE_FULL");
                }
                TableSessionJpa.SessionClient sc = new TableSessionJpa.SessionClient();
                sc.setClientSessionId(clientSessionId);
                sc.setLabel("Coperto " + (fresh.getClients().size() + 1));
                sc.setReady(false);
                sc.setJoinedAt(OffsetDateTime.now());
                fresh.getClients().add(sc);
                tableSessionRepository.save(fresh);
                log.info("session join sessionId={} tableId={} idAgency={} clientSessionId={}",
                        fresh.getId(), tableId, agencyId, clientSessionId);
                emit(fresh.getId(), "state");
            }
            return buildJoinResponse(fresh, clientSessionId);
        }
    }

    // =====================================================================
    // ============================= STATE =================================
    // =====================================================================

    public Map<String, Object> getState(String sessionId, String clientSessionId) {
        Optional<TableSessionJpa> opt = tableSessionRepository.findById(sessionId);
        if (opt.isEmpty()) return null;
        if (clientSessionId == null || clientSessionId.isBlank() || findClient(opt.get(), clientSessionId) == null) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "NOT_JOINED");
        }
        return buildStateResponse(opt.get(), clientSessionId, false);
    }

    /** Locale della sessione, null se non esiste. */
    public Long agencyOf(String sessionId) {
        return tableSessionRepository.findById(sessionId).map(TableSessionJpa::getIdAgency).orElse(null);
    }

    public Map<String, Object> getWaiterState(String sessionId) {
        Optional<TableSessionJpa> opt = tableSessionRepository.findById(sessionId);
        if (opt.isEmpty()) return null;
        return buildStateResponse(opt.get(), null, true);
    }

    public Map<String, Object> getWaiterStateByTableId(long tableId) {
        Optional<TableSessionJpa> opt = tableSessionRepository
                .findByTableIdAndStatus(tableId, SessionStatus.OPEN);
        if (opt.isEmpty()) return null;
        return buildStateResponse(opt.get(), null, true);
    }

    // =====================================================================
    // ============================ READY ==================================
    // =====================================================================

    public Map<String, Object> setReady(String sessionId, String clientSessionId, List<AddComandOrder> draftOrder) {
        if (clientSessionId == null || clientSessionId.isBlank()) return errorResp(400, "INVALID_PAYLOAD");
        if (!validDraftQuantities(draftOrder)) return errorResp(400, "INVALID_QUANTITY");
        Optional<TableSessionJpa> opt = tableSessionRepository.findById(sessionId);
        if (opt.isEmpty()) return errorResp(404, "SESSION_NOT_FOUND");

        synchronized (sessionId.intern()) {
            TableSessionJpa session = tableSessionRepository.findById(sessionId).orElse(null);
            if (session == null) return errorResp(404, "SESSION_NOT_FOUND");
            if (session.getStatus() != SessionStatus.OPEN) return errorResp(409, "SESSION_NOT_OPEN");

            TableSessionJpa.SessionClient sc = findClient(session, clientSessionId);
            if (sc == null) return errorResp(403, "NOT_JOINED");
            // Bozza verificata subito sul catalogo (prodotti, ingredienti, varianti esaurite): l'errore arriva al
            // cliente ora, invece di far saltare in silenzio la sua comanda all'invio del tavolo
            if (draftOrder != null && !draftOrder.isEmpty()) {
                try {
                    orderComandService.orderList(session.getIdAgency(), 0L, draftOrder, "draft-check");
                } catch (OrderRejectedException e) {
                    Map<String, Object> err = errorResp(e.getStatus(), "INVALID_ORDER");
                    err.put("message", e.getMessage());
                    return err;
                }
            }
            sc.setDraftOrder(draftOrder == null ? new ArrayList<>() : draftOrder);
            sc.setReady(true);
            sc.setLastReadyAt(OffsetDateTime.now());
            tableSessionRepository.save(session);
            emit(sessionId, "state");
            return buildStateResponse(session, clientSessionId, false);
        }
    }

    public Map<String, Object> setNotReady(String sessionId, String clientSessionId) {
        if (clientSessionId == null || clientSessionId.isBlank()) return errorResp(400, "INVALID_PAYLOAD");
        synchronized (sessionId.intern()) {
            Optional<TableSessionJpa> opt = tableSessionRepository.findById(sessionId);
            if (opt.isEmpty()) return errorResp(404, "SESSION_NOT_FOUND");
            TableSessionJpa session = opt.get();
            if (session.getStatus() != SessionStatus.OPEN) return errorResp(409, "SESSION_NOT_OPEN");
            TableSessionJpa.SessionClient sc = findClient(session, clientSessionId);
            if (sc == null) return errorResp(403, "NOT_JOINED");
            sc.setReady(false);
            tableSessionRepository.save(session);
            emit(sessionId, "state");
            return buildStateResponse(session, clientSessionId, false);
        }
    }

    // =====================================================================
    // ============================ SUBMIT =================================
    // =====================================================================

    public Map<String, Object> submit(String sessionId, String clientSessionId) {
        synchronized (sessionId.intern()) {
            Optional<TableSessionJpa> opt = tableSessionRepository.findById(sessionId);
            if (opt.isEmpty()) return errorResp(404, "SESSION_NOT_FOUND");
            TableSessionJpa session = opt.get();
            if (clientSessionId == null || findClient(session, clientSessionId) == null) return errorResp(403, "NOT_JOINED");
            if (session.getStatus() != SessionStatus.OPEN) return errorResp(409, "NOT_SUBMITTABLE");
            return doSubmit(session, false);
        }
    }

    public Map<String, Object> forceSubmit(long tableId) {
        Optional<TableSessionJpa> opt = tableSessionRepository
                .findByTableIdAndStatus(tableId, SessionStatus.OPEN);
        if (opt.isEmpty()) return errorResp(404, "SESSION_NOT_FOUND");
        TableSessionJpa session = opt.get();
        synchronized (session.getId().intern()) {
            TableSessionJpa fresh = tableSessionRepository.findById(session.getId()).orElse(session);
            if (fresh.getStatus() != SessionStatus.OPEN) return errorResp(409, "NOT_SUBMITTABLE");
            return doSubmit(fresh, true);
        }
    }

    private Map<String, Object> doSubmit(TableSessionJpa session, boolean force) {
        long idAgency = session.getIdAgency();
        long tableId = session.getTableId();

        List<TableSessionJpa.SessionClient> readyClients = session.getClients().stream()
                .filter(TableSessionJpa.SessionClient::isReady)
                .filter(c -> c.getDraftOrder() != null && !c.getDraftOrder().isEmpty())
                .collect(Collectors.toList());

        if (readyClients.isEmpty()) return errorResp(409, "NOT_SUBMITTABLE");

        // Prepagamento al tavolo: ogni cliente paga la propria comanda (non per l'invio forzato dal cameriere)
        boolean prepay = !force && orderComandService.requiresPrepayment(idAgency, PrepaymentPolicy.Channel.TABLE);
        List<TableSessionJpa.SubmittedComand> created = new ArrayList<>();
        for (TableSessionJpa.SessionClient sc : readyClients) {
            try {
                String comandId = createComandForClient(idAgency, tableId, session.getId(),
                        sc.getClientSessionId(), sc.getDraftOrder(), prepay);
                if (comandId != null) {
                    created.add(new TableSessionJpa.SubmittedComand(sc.getClientSessionId(), comandId));
                }
            } catch (Exception e) {
                ErrorLog.logger.error("Errore creazione comand per clientSessionId="
                        + sc.getClientSessionId() + " sessionId=" + session.getId(), e);
            }
        }

        if (created.isEmpty()) return errorResp(409, "NOT_SUBMITTABLE");

        // Giro inviato: la sessione resta OPEN (stesso codice, stessi clienti) per i giri successivi
        // (es. dolci dopo i primi) finché lo staff non chiude/libera il tavolo. Lo storico delle comande
        // inviate si accumula; "pronto" e bozze si azzerano per il prossimo giro (solo per chi è stato inviato:
        // con l'invio forzato del cameriere chi non era pronto conserva la propria bozza).
        session.setSubmittedAt(OffsetDateTime.now());
        List<TableSessionJpa.SubmittedComand> history = session.getComands() == null
                ? new ArrayList<>() : new ArrayList<>(session.getComands());
        history.addAll(created);
        session.setComands(history);
        for (TableSessionJpa.SessionClient c : readyClients) {
            c.setReady(false);
            c.setDraftOrder(new ArrayList<>());
        }
        // mark TableEntity busy in sync with what waiter probably already set
        ensureTableBusy(tableId, idAgency, session.getId(), session.getSeats());
        tableSessionRepository.save(session);

        log.info("session submit sessionId={} tableId={} idAgency={} comandCount={} force={}",
                session.getId(), tableId, idAgency, created.size(), force);

        emit(session.getId(), "submitted");
        // Push allo staff: una sola notifica per l'invio del tavolo. Niente push se l'invio l'ha forzato il cameriere
        // o se le comande aspettano il prepagamento (partirà da OrderComandService.onPaymentCompleted).
        if (!force && !prepay && staffPushNotifier != null) {
            staffPushNotifier.newOrder(idAgency, created.stream().map(TableSessionJpa.SubmittedComand::getComandId).toList());
        }
        return buildStateResponse(session, null, false);
    }

    private String createComandForClient(long idAgency, long tableId, String tableSessionId,
                                         String clientSessionId, List<AddComandOrder> draftOrders, boolean prepay) {
        String comandId = UUID.randomUUID().toString() + "_" + System.currentTimeMillis();
        List<Order> orders = orderComandService.orderList(idAgency, 0L, draftOrders, comandId);
        ComandFromWaiterJpa comand = new ComandFromWaiterJpa(idAgency, tableId, 0L,
                prepay ? ComandStatus.AWAIT_PAYMENT : ComandStatus.AWAIT, orders, tableSessionId);
        comand.setComandWaiterType(ComandWaiterType.TABLE);
        comand.setClientSessionId(clientSessionId);
        comand.appendHistory(ComandHistoryEntry.created(ComandHistoryEntry.client(), comand.getStatus()));
        Comand saved = mongoComandRepository.save(comand);
        // Prepagamento: stampa/dashboard partono solo a pagamento confermato (OrderComandService.onPaymentCompleted)
        if (!prepay) orderComandService.notifyComandCreated(saved);
        return saved.getId();
    }

    private void ensureTableBusy(long tableId, long idAgency, String sessionId, int seats) {
        try {
            Optional<TableDto> tOpt = tableUtils.findByIdAndIdAgencyAndDeleted(tableId, idAgency);
            if (tOpt.isEmpty()) return;
            TableDto t = tOpt.get();
            boolean changed = false;
            if (!t.isBusy()) { t.setBusy(true); changed = true; }
            if (t.getSessionId() == null || !t.getSessionId().equals(sessionId)) {
                t.setSessionId(sessionId); changed = true;
            }
            if (seats > 0 && t.getSeats() != seats) { t.setSeats(seats); changed = true; }
            if (changed) tableUtils.save(t, idAgency);
        } catch (Exception e) {
            ErrorLog.logger.error("Errore ensureTableBusy tableId=" + tableId, e);
        }
    }

    // =====================================================================
    // ===================== WAITER OPEN / SEATS / CLOSE ===================
    // =====================================================================

    public Map<String, Object> openSession(long tableId, long idAgency, int seats) {
        if (seats < 1) return errorResp(400, "INVALID_SEATS");
        Optional<TableDto> tOpt = tableUtils.findByIdAndIdAgencyAndDeleted(tableId, idAgency);
        if (tOpt.isEmpty()) return errorResp(404, "TABLE_NOT_FOUND");
        TableDto table = tOpt.get();

        Optional<TableSessionJpa> existing = tableSessionRepository
                .findByTableIdAndStatus(tableId, SessionStatus.OPEN);
        if (existing.isPresent()) return errorResp(409, "TABLE_ALREADY_OPEN");
        if (table.isBusy()) return errorResp(409, "TABLE_ALREADY_OPEN");

        String sessionId = UUID.randomUUID().toString() + "_" + System.currentTimeMillis();
        String accessCode = generateCode();

        TableSessionJpa session = new TableSessionJpa();
        session.setId(sessionId);
        session.setTableId(tableId);
        session.setIdAgency(idAgency);
        session.setLocalname(table.getLocation());
        session.setAccessCode(accessCode);
        session.setSeats(seats);
        session.setStatus(SessionStatus.OPEN);
        session.setCreatedAt(OffsetDateTime.now());
        try {
            // insert (non save): con l'indice unico parziale una seconda OPEN sullo stesso tavolo fallisce
            tableSessionRepository.insert(session);
        } catch (DuplicateKeyException e) {
            // apertura concorrente: restituiamo la sessione già aperta
            Optional<TableSessionJpa> winner = tableSessionRepository.findByTableIdAndStatus(tableId, SessionStatus.OPEN);
            if (winner.isEmpty() || winner.get().getIdAgency() != idAgency) return errorResp(409, "TABLE_ALREADY_OPEN");
            TableSessionJpa w = winner.get();
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("sessionId", w.getId());
            resp.put("accessCode", w.getAccessCode());
            resp.put("seats", w.getSeats());
            resp.put("tableId", tableId);
            return resp;
        }

        table.setBusy(true);
        table.setSeats(seats);
        table.setSessionId(sessionId);
        // stesso codice della sessione anche sul tavolo (dashboard / getAll)
        table.setCode(accessCode);
        tableUtils.save(table, idAgency);

        log.info("session open sessionId={} tableId={} idAgency={} seats={}",
                sessionId, tableId, idAgency, seats);

        emit(sessionId, "state");

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("sessionId", sessionId);
        resp.put("accessCode", accessCode);
        resp.put("seats", seats);
        resp.put("tableId", tableId);
        return resp;
    }

    public Map<String, Object> updateSeats(long tableId, long idAgency, int seats) {
        if (seats < 1) return errorResp(400, "INVALID_SEATS");
        Optional<TableSessionJpa> opt = tableSessionRepository
                .findByTableIdAndStatus(tableId, SessionStatus.OPEN);
        if (opt.isEmpty()) return errorResp(404, "SESSION_NOT_FOUND");
        TableSessionJpa session = opt.get();
        if (session.getIdAgency() != idAgency) return errorResp(403, "FORBIDDEN");

        synchronized (session.getId().intern()) {
            TableSessionJpa fresh = tableSessionRepository.findById(session.getId()).orElse(session);
            fresh.setSeats(seats);
            tableSessionRepository.save(fresh);

            Optional<TableDto> tOpt = tableUtils.findByIdAndIdAgencyAndDeleted(tableId, idAgency);
            tOpt.ifPresent(t -> { t.setSeats(seats); tableUtils.save(t, idAgency); });

            emit(fresh.getId(), "state");
            return buildStateResponse(fresh, null, true);
        }
    }

    public Map<String, Object> closeSession(long tableId, long idAgency) {
        return closeSession(tableId, idAgency, 0L);
    }

    /**
     * Chiusura del tavolo dal cameriere/dashboard (POST /api/tables/{id}/session/close): chiude la sessione, libera il
     * tavolo e chiude le comande della sessione come /freeAndClose (mai accettate → DELETED, accettate → COMPLETED).
     * Senza questo passaggio gli ordini QR non ancora accettati restavano in AWAIT su un tavolo ormai libero.
     */
    public Map<String, Object> closeSession(long tableId, long idAgency, long idUser) {
        Optional<TableSessionJpa> opt = tableSessionRepository
                .findByTableIdAndStatus(tableId, SessionStatus.OPEN);
        if (opt.isEmpty()) {
            // also try submitted (post-submit close)
            // we don't currently index submitted sessions by tableId — best-effort no-op
        }
        TableSessionJpa session = opt.orElse(null);
        Optional<TableDto> pinned = Optional.empty();
        if (session == null) {
            // try to find any session pinned in TableEntity
            pinned = tableUtils.findByIdAndIdAgencyAndDeleted(tableId, idAgency);
            if (pinned.isPresent() && pinned.get().getSessionId() != null && !pinned.get().getSessionId().isEmpty()) {
                session = tableSessionRepository.findById(pinned.get().getSessionId()).orElse(null);
            }
        }
        // Ordini già pagati e mai accettati: la chiusura si ferma qui, prima di cambiare qualsiasi cosa
        if (session == null || session.getIdAgency() == idAgency) {
            try {
                requireNoPaidToDecide(tableId, idAgency);
            } catch (OrderRejectedException e) {
                Map<String, Object> blocked = errorResp(e.getStatus(), e.getCode());
                blocked.put("code", e.getCode());
                blocked.put("message", e.getMessage());
                return blocked;
            }
        }
        if (session == null) {
            // Tavolo occupato senza sessione Mongo (aperto prima delle sessioni al tavolo, o sessione persa):
            // la chiusura deve comunque liberarlo, altrimenti resta occupato e non si può né chiudere né riaprire
            // (openSession risponde 409 su un tavolo busy).
            if (pinned.isEmpty()) return errorResp(404, "TABLE_NOT_FOUND");
            TableDto t = pinned.get();
            boolean occupied = t.isBusy() || (t.getSessionId() != null && !t.getSessionId().isEmpty());
            if (!occupied) return errorResp(404, "SESSION_NOT_FOUND");
            closeComands(t.getSessionId(), idAgency, idUser);
            freeTableRow(t, idAgency);
            log.info("session close without session document tableId={} idAgency={}", tableId, idAgency);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("sessionId", null);
            resp.put("status", "CLOSED");
            return resp;
        }
        if (session.getIdAgency() != idAgency) return errorResp(403, "FORBIDDEN");

        synchronized (session.getId().intern()) {
            TableSessionJpa fresh = markClosed(session);
            closeComands(fresh.getId(), idAgency, idUser);

            Optional<TableDto> tOpt = tableUtils.findByIdAndIdAgencyAndDeleted(tableId, idAgency);
            tOpt.ifPresent(t -> {
                // tavolo legato a un'altra sessione (es. aperto con il vecchio /takes): chiudo anche quelle comande
                if (t.getSessionId() != null && !t.getSessionId().equals(fresh.getId())) {
                    closeComands(t.getSessionId(), idAgency, idUser);
                }
                freeTableRow(t, idAgency);
            });

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("sessionId", fresh.getId());
            resp.put("status", "CLOSED");
            return resp;
        }
    }

    private void closeComands(String sessionId, long idAgency, long idUser) {
        if (tableComandCloser == null || sessionId == null || sessionId.isBlank()) return;
        try {
            TableComandCloser.Result r = tableComandCloser.closeSessionComands(sessionId, idAgency, idUser, "closeSession");
            if (r.any()) {
                log.info("session close comands sessionId={} idAgency={} cancelled={} completed={}",
                        sessionId, idAgency, r.cancelled(), r.completed());
            }
        } catch (Exception e) {
            ErrorLog.logger.error("Errore chiusura comande della sessione " + sessionId, e);
        }
    }

    /**
     * Ordini pagati online e mai accettati sul tavolo (sessione aperta e sessione fissata sul tavolo, se diverse).
     *
     * @throws OrderRejectedException 409: vanno accettati o rifiutati prima di chiudere
     */
    public void requireNoPaidToDecide(long tableId, long idAgency) {
        if (tableComandCloser == null) return;
        String pinned = tableUtils.findByIdAndIdAgencyAndDeleted(tableId, idAgency).map(TableDto::getSessionId).orElse(null);
        tableComandCloser.requireNoPaidToDecide(idAgency, currentSessionId(tableId, idAgency), pinned);
    }

    private void freeTableRow(TableDto t, long idAgency) {
        t.setBusy(false);
        t.setSeats(0);
        t.setSessionId("");
        t.setCode("");
        tableUtils.save(t, idAgency);
    }

    /**
     * Sessione attualmente legata al tavolo: quella OPEN, altrimenti quella fissata sul tavolo (es. SUBMITTED).
     * Da leggere PRIMA di liberare il tavolo con i vecchi endpoint /free, che azzerano il sessionId.
     */
    public String currentSessionId(long tableId, long idAgency) {
        Optional<TableSessionJpa> open = tableSessionRepository.findByTableIdAndStatus(tableId, SessionStatus.OPEN);
        if (open.isPresent()) return open.get().getIdAgency() == idAgency ? open.get().getId() : null;
        return tableUtils.findByIdAndIdAgencyAndDeleted(tableId, idAgency)
                .map(TableDto::getSessionId)
                .filter(id -> id != null && !id.isEmpty())
                .orElse(null);
    }

    /** Chiude la sessione (tavolo già liberato dal chiamante): scarta le bozze e avvisa i clienti via SSE. */
    public void closeSessionById(String sessionId, long idAgency) {
        if (sessionId == null || sessionId.isBlank()) return;
        TableSessionJpa session = tableSessionRepository.findById(sessionId).orElse(null);
        if (session == null || session.getIdAgency() != idAgency || session.getStatus() == SessionStatus.CLOSED) return;
        synchronized (session.getId().intern()) {
            markClosed(session);
            closeComands(session.getId(), idAgency, 0L);
        }
    }

    private TableSessionJpa markClosed(TableSessionJpa session) {
        TableSessionJpa fresh = tableSessionRepository.findById(session.getId()).orElse(session);
        fresh.setStatus(SessionStatus.CLOSED);
        fresh.setClosedAt(OffsetDateTime.now());
        // discard drafts
        for (TableSessionJpa.SessionClient c : fresh.getClients()) {
            c.setDraftOrder(new ArrayList<>());
            c.setReady(false);
        }
        tableSessionRepository.save(fresh);
        log.info("session close sessionId={} tableId={} idAgency={}",
                fresh.getId(), fresh.getTableId(), fresh.getIdAgency());
        emit(fresh.getId(), "closed");
        return fresh;
    }

    // =====================================================================
    // ============================ HELPERS ================================
    // =====================================================================

    public boolean isAgencyOwner(long tableId, long idAgency) {
        Optional<TableDto> tOpt = tableUtils.findByIdAndIdAgencyAndDeleted(tableId, idAgency);
        return tOpt.isPresent();
    }

    private void emit(String sessionId, String type) {
        try {
            tableSessionUpdateProducer.sendUpdate(sessionId, type);
        } catch (Exception e) {
            ErrorLog.logger.error("Errore emit kafka table-session-updated sessionId=" + sessionId, e);
        }
    }

    private static String currentClientIp() {
        // remoteAddr (non X-Forwarded-For, che è controllabile dal client): dietro proxy ci pensa forward-headers-strategy
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            return attrs.getRequest().getRemoteAddr();
        }
        return "unknown";
    }

    private static boolean validDraftQuantities(List<AddComandOrder> draftOrder) {
        if (draftOrder == null) return true;
        for (AddComandOrder o : draftOrder) {
            if (o == null || o.getProducts() == null) return false;
            for (var p : o.getProducts()) {
                if (p == null || p.getQuantity() < OrderComandService.MIN_QUANTITY
                        || p.getQuantity() > OrderComandService.MAX_QUANTITY) return false;
            }
        }
        return true;
    }

    private Long resolveAgencyByLocalname(String localname) {
        if (localname == null || localname.isBlank()) return null;
        return userRepository.findByUsernameAndDeleted(localname, false)
                .map(u -> u.getIdAgency()).orElse(null);
    }

    private TableSessionJpa.SessionClient findClient(TableSessionJpa s, String clientSessionId) {
        return s.getClients().stream()
                .filter(c -> clientSessionId.equals(c.getClientSessionId()))
                .findFirst().orElse(null);
    }

    private Map<String, Object> buildJoinResponse(TableSessionJpa s, String youId) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("sessionId", s.getId());
        resp.put("tableId", s.getTableId());
        resp.put("seats", s.getSeats());
        resp.put("status", s.getStatus().toString());

        TableSessionJpa.SessionClient you = findClient(s, youId);
        if (you != null) {
            Map<String, Object> youMap = new LinkedHashMap<>();
            youMap.put("clientSessionId", you.getClientSessionId());
            youMap.put("label", you.getLabel());
            youMap.put("ready", you.isReady());
            resp.put("you", youMap);
        }
        resp.put("clients", buildClientsList(s, youId, false));
        return resp;
    }

    private Map<String, Object> buildStateResponse(TableSessionJpa s, String youId, boolean waiterView) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("sessionId", s.getId());
        resp.put("tableId", s.getTableId());
        // table name lookup
        try {
            tableUtils.findById(s.getTableId()).ifPresent(t -> resp.put("tableName", t.getName()));
        } catch (Exception ignored) {}
        resp.put("seats", s.getSeats());
        if (waiterView) {
            resp.put("accessCode", s.getAccessCode());
        }
        resp.put("status", s.getStatus().toString());
        // Dal secondo giro chi ha già ordinato e non si è rimesso "pronto" non blocca gli altri
        // (es. solo due persone ordinano il dolce); al primo giro devono essere pronti tutti.
        Set<String> alreadyOrdered = s.getComands() == null ? Set.of() : s.getComands().stream()
                .map(TableSessionJpa.SubmittedComand::getClientSessionId).collect(Collectors.toSet());
        boolean submittable = s.getStatus() == SessionStatus.OPEN
                && !s.getClients().isEmpty()
                && s.getClients().stream().allMatch(c -> c.isReady() || alreadyOrdered.contains(c.getClientSessionId()))
                && s.getClients().stream().anyMatch(c -> c.isReady() && c.getDraftOrder() != null && !c.getDraftOrder().isEmpty());
        resp.put("submittable", submittable);
        resp.put("clients", buildClientsList(s, youId, waiterView));

        List<Map<String, Object>> comands = new ArrayList<>();
        if (s.getComands() != null) {
            // fetch all referenced comands at once
            List<String> ids = s.getComands().stream().map(TableSessionJpa.SubmittedComand::getComandId).collect(Collectors.toList());
            Map<String, ComandStatus> statusByComand = new HashMap<>();
            if (!ids.isEmpty()) {
                List<Comand> existing = mongoComandRepository.findByTableSessionIdAndIdAgencyAndStatusIn(
                        s.getId(), s.getIdAgency(),
                        Arrays.asList(ComandStatus.AWAIT.toString(), ComandStatus.PENDING.toString(),
                                ComandStatus.PROGRESS.toString(), ComandStatus.COMPLETED.toString(),
                                ComandStatus.DELETED.toString(), ComandStatus.AWAIT_PAYMENT.toString(),
                                ComandStatus.AWAIT_APPROVAL.toString()));
                for (Comand c : existing) statusByComand.put(c.getId(), c.getStatus());
            }
            for (TableSessionJpa.SubmittedComand sub : s.getComands()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("clientSessionId", sub.getClientSessionId());
                m.put("comandId", sub.getComandId());
                ComandStatus st = statusByComand.get(sub.getComandId());
                m.put("status", st == null ? "AWAIT" : st.toString());
                comands.add(m);
            }
        }
        resp.put("comands", comands);
        return resp;
    }

    private List<Map<String, Object>> buildClientsList(TableSessionJpa s, String youId, boolean waiterView) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (TableSessionJpa.SessionClient c : s.getClients()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("clientSessionId", c.getClientSessionId());
            m.put("label", c.getLabel());
            m.put("ready", c.isReady());
            m.put("isYou", youId != null && youId.equals(c.getClientSessionId()));
            m.put("draftItemsCount", c.getDraftOrder() == null ? 0
                    : c.getDraftOrder().stream().mapToInt(o -> o.getProducts() == null ? 0 : o.getProducts().size()).sum());
            if (waiterView) {
                m.put("draftOrder", c.getDraftOrder() == null ? new ArrayList<>() : c.getDraftOrder());
            }
            list.add(m);
        }
        return list;
    }

    private Map<String, Object> errorResp(int httpStatus, String code) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("__status", httpStatus);
        m.put("error", code);
        return m;
    }

    public static int extractStatus(Map<String, Object> resp) {
        Object s = resp.get("__status");
        if (s instanceof Integer) {
            resp.remove("__status");
            return (Integer) s;
        }
        return 200;
    }

    private static String generateCode() {
        StringBuilder sb = new StringBuilder(4);
        for (int i = 0; i < 4; i++) sb.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        return sb.toString();
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        byte[] ab = a.getBytes();
        byte[] bb = b.getBytes();
        if (ab.length != bb.length) return false;
        return MessageDigest.isEqual(ab, bb);
    }
}
