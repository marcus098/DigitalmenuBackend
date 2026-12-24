package com.modules.tablemodule.service;

import com.modules.common.finders.OrderUtils;
import com.modules.common.logs.errorlog.ErrorLog;
import com.modules.common.model.Comand;
import com.modules.common.model.ComandHistoryEntry;
import com.modules.common.model.ComandTakenBy;
import com.modules.common.model.EntityLog;
import com.modules.common.model.enums.ComandStatus;
import com.modules.common.model.enums.LogOperation;
import com.modules.ordermodule.event.ComandStatusChangedEvent;
import com.modules.ordermodule.exception.OrderRejectedException;
import com.modules.ordermodule.service.ComandHistory;
import com.modules.ordermodule.service.ComandPaymentOperations;
import com.modules.servletconfiguration.security.AuthenticatedUserProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Chiusura delle comande di una sessione al tavolo quando il tavolo viene chiuso/liberato, unica per tutti i percorsi
 * (GET /api/tables/freeAndClose, GET /api/tables/deleteAndClose, POST /api/tables/{id}/session/close):
 * <ul>
 *   <li>mai accettate dalla sala (AWAIT, ordini da QR; AWAIT_PAYMENT, prepagamento non concluso) → DELETED,
 *       con {@link ComandStatusChangedEvent} così le autorizzazioni di pagamento vengono annullate;</li>
 *   <li>accettate o in cucina (PENDING, PROGRESS) → COMPLETED;</li>
 *   <li>pagate online (o con la carta autorizzata) e mai accettate → mai toccate: il cliente ha già dato i soldi.
 *       La chiusura fatta da una persona si ferma prima ({@link #requireNoPaidToDecide}); una chiusura che non può
 *       chiedere a nessuno lascia l'ordine dov'è, tra quelli da accettare o rifiutare.</li>
 * </ul>
 * Gli update sono condizionali sullo stato letto: una transizione concorrente (es. il cameriere accetta l'ordine
 * proprio ora, o il webhook di pagamento) non viene sovrascritta.
 */
@Component
public class TableComandCloser {

    /** Mai prese in carico dallo staff: alla chiusura del tavolo vanno annullate, non incassate. */
    static final List<ComandStatus> NEVER_ACCEPTED = List.of(ComandStatus.AWAIT, ComandStatus.AWAIT_PAYMENT);
    /** Accettate o in preparazione: alla chiusura del tavolo vengono completate. */
    static final List<ComandStatus> ACCEPTED = List.of(ComandStatus.PENDING, ComandStatus.PROGRESS);

    /** Codice dell'errore 409: ci sono ordini pagati da accettare o rifiutare prima di chiudere il tavolo. */
    public static final String PAID_ORDERS_TO_DECIDE = "PAID_ORDERS_TO_DECIDE";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");

    @Autowired
    private OrderUtils orderUtils;
    @Autowired
    private ApplicationEventPublisher eventPublisher;
    /** Per il nome di chi chiude il tavolo nello storico delle comande; assente nei test unitari. */
    @Autowired(required = false)
    private AuthenticatedUserProvider authUserProvider;
    /** Pagamenti della comanda; assente nei test unitari. */
    @Autowired(required = false)
    private ObjectProvider<ComandPaymentOperations> paymentOperations;

    public record Result(int cancelled, int completed) {
        public boolean any() { return cancelled + completed > 0; }
    }

    public static ComandStatus targetStatus(ComandStatus current) {
        if (NEVER_ACCEPTED.contains(current)) return ComandStatus.DELETED;
        if (ACCEPTED.contains(current)) return ComandStatus.COMPLETED;
        return null;
    }

    /**
     * Da chiamare prima di chiudere il tavolo, senza aver ancora cambiato niente.
     *
     * @param sessionIds sessioni legate al tavolo (null/vuote ignorate)
     * @throws OrderRejectedException 409 {@link #PAID_ORDERS_TO_DECIDE} con l'elenco degli ordini pagati online e mai
     *                                accettati: vanno prima accettati o rifiutati
     */
    public void requireNoPaidToDecide(long idAgency, String... sessionIds) {
        List<Comand> paid = Stream.of(sessionIds).filter(id -> id != null && !id.isBlank()).distinct()
                .flatMap(id -> {
                    List<Comand> waiting = orderUtils.findByTableSessionIdAndIdAgencyAndStatusIn(id, idAgency,
                            NEVER_ACCEPTED.stream().map(Enum::name).toList());
                    return waiting == null ? Stream.<Comand>empty() : waiting.stream();
                })
                .filter(this::isPaidOnline).toList();
        if (paid.isEmpty()) return;
        String list = paid.stream()
                .map(c -> c.getCreatedAt() == null ? c.getId() : "ore " + c.getCreatedAt().format(TIME))
                .collect(Collectors.joining(", "));
        throw new OrderRejectedException(409, PAID_ORDERS_TO_DECIDE, paid.size() == 1
                ? "Il tavolo ha un ordine già pagato online e non ancora accettato (" + list + "). Accettalo o rifiutalo, poi chiudi il tavolo."
                : "Il tavolo ha " + paid.size() + " ordini già pagati online e non ancora accettati (" + list + "). Accettali o rifiutali, poi chiudi il tavolo.");
    }

    /** Pagata o con la carta autorizzata: lo dice la comanda o, se non è ancora aggiornata, il pagamento. */
    private boolean isPaidOnline(Comand c) {
        if (Boolean.TRUE.equals(c.getPaid()) || Boolean.TRUE.equals(c.getPaymentAuthorized())) return true;
        ComandPaymentOperations payments = paymentOperations == null ? null : paymentOperations.getIfAvailable();
        return payments != null && payments.isPaidOrAuthorized(c.getId());
    }

    /**
     * @param sessionId sessione al tavolo (tableSessionId delle comande); null/vuota = nessuna comanda
     * @param caller    descrizione per i log ("freeAndClose", "session/close", ...)
     */
    public Result closeSessionComands(String sessionId, long idAgency, long idUser, String caller) {
        if (sessionId == null || sessionId.isBlank()) return new Result(0, 0);
        List<String> statuses = new ArrayList<>();
        NEVER_ACCEPTED.forEach(s -> statuses.add(s.name()));
        ACCEPTED.forEach(s -> statuses.add(s.name()));
        List<Comand> comands = orderUtils.findByTableSessionIdAndIdAgencyAndStatusIn(sessionId, idAgency, statuses);
        if (comands == null || comands.isEmpty()) return new Result(0, 0);

        int cancelled = 0;
        int completed = 0;
        List<EntityLog<?>> logs = new ArrayList<>();
        ComandTakenBy actor = ComandHistory.currentActor(authUserProvider);
        if (actor.getId() == null) actor = new ComandTakenBy(idUser, null);
        for (Comand comand : comands) {
            ComandStatus oldStatus = comand.getStatus();
            ComandStatus newStatus = targetStatus(oldStatus);
            if (newStatus == null) continue;
            ComandHistoryEntry entry = ComandHistoryEntry.status(actor, oldStatus, newStatus);
            // update condizionale per singola comanda (solo status): non sovrascrive paid/paymentIntentId del webhook
            // e permette di pubblicare l'evento solo per le comande effettivamente annullate
            boolean moved = newStatus == ComandStatus.DELETED
                    ? !isPaidOnline(comand) && orderUtils.cancelIfUnpaid(comand.getId(), idAgency, oldStatus, entry)
                    : orderUtils.updateStatusIfIn(List.of(comand.getId()), idAgency, List.of(oldStatus), newStatus, entry) > 0;
            if (!moved) {
                if (newStatus == ComandStatus.DELETED) {
                    ErrorLog.logger.warn("Comanda {} non annullata alla chiusura del tavolo ({}): pagata online o appena "
                            + "accettata", comand.getId(), caller);
                }
                continue;
            }
            comand.setStatus(newStatus);
            logs.add(new EntityLog<>(LogOperation.OTHER, oldStatus, newStatus,
                    "function " + caller + " (chiusura tavolo) for comand " + comand.getId(), idUser, idAgency));
            if (newStatus == ComandStatus.DELETED) {
                cancelled++;
                try {
                    // annulla eventuali pagamenti autorizzati e non incassati (PaymentEventsListener)
                    eventPublisher.publishEvent(new ComandStatusChangedEvent(comand.getId(), String.valueOf(idAgency),
                            oldStatus, ComandStatus.DELETED));
                } catch (Exception e) {
                    ErrorLog.logger.error("Errore pubblicazione ComandStatusChangedEvent comandId=" + comand.getId(), e);
                }
            } else {
                completed++;
            }
        }
        if (!logs.isEmpty()) orderUtils.saveAllLogs(logs);
        return new Result(cancelled, completed);
    }
}
