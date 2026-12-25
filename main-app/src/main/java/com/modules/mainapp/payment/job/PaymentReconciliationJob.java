package com.modules.mainapp.payment.job;

import com.modules.common.logs.errorlog.ErrorLog;
import com.modules.common.model.Comand;
import com.modules.common.model.enums.ComandStatus;
import com.modules.mainapp.payment.PaymentAuthorizationVoidedEvent;
import com.modules.mainapp.payment.PaymentAuthorizedEvent;
import com.modules.mainapp.payment.PaymentCompletedEvent;
import com.modules.mainapp.payment.PaymentRefundedEvent;
import com.modules.mainapp.payment.entity.PaymentJpa;
import com.modules.mainapp.payment.listener.PaymentEventsListener;
import com.modules.mainapp.payment.repository.PaymentRepository;
import com.modules.ordermodule.model.ComandJpa;
import com.modules.ordermodule.service.ComandStatusUpdater;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.modules.mainapp.payment.service.PaymentService.*;

/**
 * Ogni minuto: riallinea le comande ai pagamenti cambiati da poco. I pagamenti stanno in PostgreSQL e le comande in
 * MongoDB: se MongoDB è fermo (o il server si riavvia) tra le due scritture, il pagamento è registrato ma la comanda
 * non lo sa, e la notifica ripetuta dal provider non riparte perché il pagamento ha già cambiato stato.
 * Qui si ripete solo l'aggiornamento della comanda, con gli stessi listener: sono update condizionali, quindi nessun
 * doppio incasso né doppio avviso, anche con più istanze o con la notifica in corso.
 */
@Component
public class PaymentReconciliationJob {

    /** Lascia finire l'aggiornamento normale, che parte subito dopo la registrazione del pagamento. */
    static final Duration SETTLE = Duration.ofSeconds(30);
    /** Ricontrolla sempre anche gli ultimi minuti già visti (registrazioni lente, orologi diversi tra istanze). */
    static final Duration OVERLAP = Duration.ofMinutes(5);
    /** Quanto indietro si guarda al riavvio, o dopo un fermo di MongoDB. */
    static final Duration LOOKBACK = Duration.ofDays(2);

    private static final List<String> STATUSES = List.of(STATUS_AUTHORIZED, STATUS_COMPLETED, STATUS_PARTIALLY_REFUNDED,
            STATUS_REFUNDED, STATUS_CANCELED);
    private static final int CHUNK = 500;

    private final PaymentRepository paymentRepository;
    private final MongoTemplate mongoTemplate;
    private final PaymentEventsListener listener;

    /** Fino a quando i pagamenti sono già stati controllati senza errori; null = appena avviato. */
    private volatile LocalDateTime checkedUntil;

    public PaymentReconciliationJob(PaymentRepository paymentRepository, MongoTemplate mongoTemplate,
                                    PaymentEventsListener listener) {
        this.paymentRepository = paymentRepository;
        this.mongoTemplate = mongoTemplate;
        this.listener = listener;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 45_000)
    public void run() {
        try {
            reconcile(LocalDateTime.now());
        } catch (Exception e) {
            // Database non raggiungibile: checkedUntil non avanza, al prossimo giro si riparte da qui
            ErrorLog.logger.error("Errore riallineamento comande e pagamenti", e);
        }
    }

    /** @return numero di comande per cui è stato ripetuto l'aggiornamento */
    public int reconcile(LocalDateTime now) {
        LocalDateTime to = now.minus(SETTLE);
        LocalDateTime oldest = now.minus(LOOKBACK);
        // min(checkedUntil, to): con il ritorno all'ora solare l'orologio torna indietro di un'ora
        LocalDateTime from = checkedUntil == null ? oldest
                : (checkedUntil.isBefore(to) ? checkedUntil : to).minus(OVERLAP);
        if (from.isBefore(oldest)) from = oldest;

        List<PaymentJpa> payments = paymentRepository
                .findByStatusInAndUpdatedAtBetweenOrderByUpdatedAtAsc(STATUSES, from, to).stream()
                .filter(p -> p.getComandId() != null && !p.getComandId().isBlank()).toList();
        int repeated = 0;
        boolean allDone = true;
        for (int i = 0; i < payments.size(); i += CHUNK) {
            List<PaymentJpa> chunk = payments.subList(i, Math.min(payments.size(), i + CHUNK));
            Map<String, Comand> comands = comandsOf(chunk);
            for (PaymentJpa p : chunk) {
                Comand c = comands.get(p.getComandId());
                if (c == null || !outOfSync(p, c)) continue;
                ErrorLog.logger.warn("Comanda {} non allineata al pagamento {} ({}): aggiornamento ripetuto",
                        c.getId(), p.getId(), p.getStatus());
                try {
                    repeat(p);
                    repeated++;
                } catch (Exception e) {
                    ErrorLog.logger.error("Errore riallineamento comanda {} pagamento {}", c.getId(), p.getId(), e);
                    allDone = false;
                }
            }
        }
        if (allDone) checkedUntil = to;
        return repeated;
    }

    /** Solo i campi del pagamento: le comande possono avere molte righe. */
    private Map<String, Comand> comandsOf(List<PaymentJpa> payments) {
        Query q = new Query(Criteria.where("_id").in(payments.stream().map(PaymentJpa::getComandId).distinct().toList()));
        q.fields().include("status", "paid", "paymentAuthorized", "paymentIntentId", "refunded", "refundOnCancel");
        Map<String, Comand> byId = new HashMap<>();
        for (Comand c : mongoTemplate.find(q, ComandJpa.class, ComandStatusUpdater.COLLECTION)) byId.put(c.getId(), c);
        return byId;
    }

    /** La comanda non racconta quello che è successo al pagamento: il suo aggiornamento si è perso. */
    static boolean outOfSync(PaymentJpa p, Comand c) {
        boolean paid = Boolean.TRUE.equals(c.getPaid());
        boolean authorized = Boolean.TRUE.equals(c.getPaymentAuthorized());
        boolean registered = c.getPaymentIntentId() != null && Objects.equals(c.getPaymentIntentId(), p.externalRef());
        // Annullata dopo l'incasso, ma il rimborso non è stato chiesto (il server si è fermato in quel momento)
        boolean refundNotRequested = c.getStatus() == ComandStatus.DELETED && Boolean.TRUE.equals(c.getRefundOnCancel())
                && p.getRefundRequestedAt() == null;
        return switch (p.getStatus()) {
            case STATUS_COMPLETED, STATUS_PARTIALLY_REFUNDED ->
                    !paid || c.getStatus() == ComandStatus.AWAIT_PAYMENT || (registered && authorized) || refundNotRequested;
            case STATUS_AUTHORIZED -> !registered || !(paid || authorized)
                    || (refundNotRequested && Boolean.TRUE.equals(p.getCapturedUpfront()));
            case STATUS_REFUNDED -> registered && (paid || !Boolean.TRUE.equals(c.getRefunded()));
            case STATUS_CANCELED -> registered && paid && authorized;
            default -> false;
        };
    }

    private void repeat(PaymentJpa p) {
        String comandId = p.getComandId();
        String idAgency = String.valueOf(p.getIdAgency());
        switch (p.getStatus()) {
            case STATUS_COMPLETED, STATUS_PARTIALLY_REFUNDED -> listener.onPaymentCompleted(
                    new PaymentCompletedEvent(comandId, idAgency, p.getAmountCents(), p.externalRef()));
            case STATUS_AUTHORIZED -> listener.onPaymentAuthorized(
                    new PaymentAuthorizedEvent(comandId, idAgency, p.getAmountCents(), p.externalRef()));
            case STATUS_REFUNDED -> listener.onPaymentRefunded(new PaymentRefundedEvent(comandId, idAgency,
                    p.getRefundedCents() != null ? p.getRefundedCents() : p.getAmountCents(), true, p.externalRef()));
            case STATUS_CANCELED -> listener.onAuthorizationVoided(
                    new PaymentAuthorizationVoidedEvent(comandId, idAgency, p.getAmountCents(), p.externalRef()));
            default -> { }
        }
    }
}
