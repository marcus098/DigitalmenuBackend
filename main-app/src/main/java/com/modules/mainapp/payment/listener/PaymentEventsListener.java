package com.modules.mainapp.payment.listener;

import com.modules.common.logs.errorlog.ErrorLog;
import com.modules.common.model.Comand;
import com.modules.common.model.enums.ComandStatus;
import com.modules.mainapp.payment.PaymentAuthorizationVoidedEvent;
import com.modules.mainapp.payment.PaymentAuthorizedEvent;
import com.modules.mainapp.payment.PaymentCompletedEvent;
import com.modules.mainapp.payment.PaymentRefundedEvent;
import com.modules.mainapp.payment.entity.PaymentJpa;
import com.modules.mainapp.payment.service.CancellationRefunds;
import com.modules.mainapp.payment.service.PaymentService;
import com.modules.ordermodule.event.ComandStatusChangedEvent;
import com.modules.ordermodule.kafka.OrderUpdateProducer;
import com.modules.ordermodule.repository.MongoComandRepository;
import com.modules.ordermodule.service.OrderComandService;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Collega pagamenti e comande:
 * <ul>
 *   <li>{@link PaymentCompletedEvent} → marca la comanda come pagata (update atomico e condizionale su Mongo,
 *       quindi idempotente); se era in AWAIT_PAYMENT la porta allo stato iniziale e fa partire la pipeline "creata"
 *       (stampa + dashboard) tramite {@link OrderComandService#onPaymentCompleted};</li>
 *   <li>{@link PaymentAuthorizedEvent} → ordine "su richiesta" autorizzato: AWAIT_PAYMENT → AWAIT_APPROVAL;
 *       comanda già partita ("Paga online" facoltativo): risulta pagata, o l'autorizzazione di troppo si annulla;</li>
 *   <li>{@link PaymentRefundedEvent} → rimborso totale del pagamento della comanda: paid = false, refunded = true, a
 *       meno che non ne resti un altro valido;</li>
 *   <li>{@link ComandStatusChangedEvent} verso DELETED → annulla gli intent Stripe ancora aperti/autorizzati
 *       (un'autorizzazione annullata non costa commissioni);</li>
 *   <li>{@link ComandStatusChangedEvent} verso PROGRESS/COMPLETED → incassa l'autorizzazione della carta;</li>
 *   <li>{@link PaymentAuthorizationVoidedEvent} → autorizzazione rilasciata: la comanda non risulta più pagata.</li>
 * </ul>
 * Gli eventi di pagamento sono pubblicati dentro la transazione JPA del webhook: i listener girano AFTER_COMMIT
 * (lo stato del pagamento è già persistito), con fallbackExecution per le chiamate fuori transazione (test).
 * Se la comanda non si può aggiornare (MongoDB fermo) l'evento è perso: lo ripete PaymentReconciliationJob, quindi ogni
 * listener deve poter girare due volte senza effetti doppi.
 */
@Component
public class PaymentEventsListener {

    static final String COMAND_COLLECTION = "comand";

    /** Comanda già partita e ancora pagabile ("Paga online" facoltativo). */
    static final List<String> ACTIVE_STATUSES = List.of(ComandStatus.AWAIT.name(), ComandStatus.PENDING.name(),
            ComandStatus.PROGRESS.name(), ComandStatus.COMPLETED.name());

    private final MongoTemplate mongoTemplate;
    private final MongoComandRepository mongoComandRepository;
    private final OrderUpdateProducer orderUpdateProducer;
    private final PaymentService paymentService;
    private final OrderComandService orderComandService;
    private final CancellationRefunds cancellationRefunds;

    public PaymentEventsListener(MongoTemplate mongoTemplate,
                                 MongoComandRepository mongoComandRepository,
                                 OrderUpdateProducer orderUpdateProducer,
                                 PaymentService paymentService,
                                 OrderComandService orderComandService,
                                 CancellationRefunds cancellationRefunds) {
        this.mongoTemplate = mongoTemplate;
        this.mongoComandRepository = mongoComandRepository;
        this.orderUpdateProducer = orderUpdateProducer;
        this.paymentService = paymentService;
        this.orderComandService = orderComandService;
        this.cancellationRefunds = cancellationRefunds;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onPaymentCompleted(PaymentCompletedEvent event) {
        if (event.comandId() == null || event.comandId().isBlank()) return;

        // $set condizionale (paid != true): niente read-modify-write che possa sovrascrivere un cambio stato concorrente
        Query query = new Query(Criteria.where("_id").is(event.comandId()).and("paid").ne(true));
        Update update = new Update()
                .set("paid", true)
                .set("paidAt", LocalDateTime.now())
                .set("paymentAuthorized", false)
                .set("refunded", false)
                .set("paymentIntentId", event.paymentIntentId());
        long modified = mongoTemplate.updateFirst(query, update, COMAND_COLLECTION).getModifiedCount();
        if (modified == 0) {
            // Incasso di un'autorizzazione (carta): la comanda era già "pagata" (garantita), ora è anche incassata
            Query authorized = new Query(Criteria.where("_id").is(event.comandId()).and("paymentAuthorized").is(true)
                    .and("paid").is(true));
            if (mongoTemplate.updateFirst(authorized, new Update().set("paymentAuthorized", false)
                    .set("paymentIntentId", event.paymentIntentId()), COMAND_COLLECTION).getModifiedCount() > 0) {
                ErrorLog.logger.info("Comanda {}: autorizzazione incassata ({} cent)", event.comandId(), event.amountCents());
                mongoComandRepository.findById(event.comandId()).ifPresent(c -> sendPaidEvent(c, true));
                refundIfCanceled(event);
                return;
            }
        }

        // Prepagamento: AWAIT_PAYMENT → stato iniziale + stampa/dashboard. Idempotente, chiamato anche se paid era
        // già true (un tentativo precedente può essersi interrotto prima della transizione).
        boolean created = false;
        try {
            created = orderComandService.onPaymentCompleted(event.comandId());
        } catch (Exception e) {
            ErrorLog.logger.error("Errore transizione comanda prepagata {}", event.comandId(), e);
        }
        refundIfCanceled(event);
        if (modified == 0) {
            ErrorLog.logger.info("Comanda {} già marcata pagata o inesistente: nessun aggiornamento", event.comandId());
            return;
        }

        mongoComandRepository.findById(event.comandId()).ifPresent(c -> {
            // Le comande ancora nascoste (AWAIT_PAYMENT) non vanno notificate; se è appena partita la pipeline
            // "creata" il relativo evento Kafka è già stato inviato, questo aggiunge solo il flag paid.
            if (c.getStatus() == ComandStatus.AWAIT_PAYMENT) return;
            sendPaidEvent(c, true);
        });
        if (created) ErrorLog.logger.info("Comanda prepagata {} confermata", event.comandId());
    }

    /** Incassato quando la comanda era già annullata (es. incasso già partito, o cliente che paga in ritardo). */
    private void refundIfCanceled(PaymentCompletedEvent event) {
        boolean canceled = mongoComandRepository.findById(event.comandId())
                .map(c -> c.getStatus() == ComandStatus.DELETED).orElse(false);
        if (canceled && !cancellationRefunds.request(event.comandId())) {
            ErrorLog.logger.error("Comanda {} pagata ({} cent, intent {}) ma già annullata: valutare il rimborso",
                    event.comandId(), event.amountCents(), event.paymentIntentId());
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onPaymentAuthorized(PaymentAuthorizedEvent event) {
        if (event.comandId() == null || event.comandId().isBlank()) return;
        boolean moved = orderComandService.onPaymentAuthorized(event.comandId(), event.paymentIntentId());
        if (moved) return;
        if (markPaidByAuthorization(event)) return;
        // Autorizzazione arrivata per una comanda che non va più pagata: annullata (es. scaduta), chiusa in cassa o
        // pagata con un altro pagamento. Si annulla così il cliente non resta con l'importo bloccato né paga due volte.
        try {
            paymentService.cancelUnneededAuthorization(event.comandId(), event.paymentIntentId());
        } catch (Exception e) {
            ErrorLog.logger.error("Errore annullamento autorizzazione tardiva comanda {}", event.comandId(), e);
        }
    }

    /**
     * "Paga online" facoltativo: la comanda era già partita, quindi non cambia stato ma l'importo è garantito e risulta
     * pagata (paymentAuthorized = "non ancora incassato"). Update condizionale: solo se ancora attiva, non pagata e non
     * chiusa in cassa, così un webhook ripetuto o due pagamenti contemporanei non vincono entrambi.
     *
     * @return true se la comanda è stata segnata pagata ora
     */
    private boolean markPaidByAuthorization(PaymentAuthorizedEvent event) {
        Query query = new Query(Criteria.where("_id").is(event.comandId()).and("status").in(ACTIVE_STATUSES)
                .and("paid").ne(true).and("paymentAuthorized").ne(true).and("checkout").exists(false));
        Update update = new Update()
                .set("paid", true)
                .set("paidAt", LocalDateTime.now())
                .set("paymentAuthorized", true)
                .set("refunded", false)
                .set("paymentIntentId", event.paymentIntentId());
        if (mongoTemplate.updateFirst(query, update, COMAND_COLLECTION).getModifiedCount() == 0) return false;
        ErrorLog.logger.info("Comanda {}: pagata online con importo autorizzato ({} cent)", event.comandId(), event.amountCents());
        mongoComandRepository.findById(event.comandId()).ifPresent(c -> {
            sendPaidEvent(c, true);
            // Già in lavorazione o completata: la presa in carico c'è già stata, si incassa subito (se fallisce, il job)
            if (c.getStatus() != ComandStatus.PROGRESS && c.getStatus() != ComandStatus.COMPLETED) return;
            try {
                paymentService.captureOnAcceptance(c.getId());
            } catch (Exception e) {
                ErrorLog.logger.error("Errore incasso autorizzazione per comanda già presa in carico {}", c.getId(), e);
            }
        });
        return true;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onPaymentRefunded(PaymentRefundedEvent event) {
        if (event.comandId() == null || event.comandId().isBlank() || !event.full()) return;
        Comand c = mongoComandRepository.findById(event.comandId()).orElse(null);
        if (c == null) return;
        if (Boolean.TRUE.equals(c.getRefundRequested())) cancellationRefunds.syncComand(c.getId());
        String registered = c.getPaymentIntentId();
        if (registered != null && !registered.equals(event.paymentRef())) {
            ErrorLog.logger.info("Comanda {}: rimborsato un pagamento diverso da quello registrato, resta com'è", c.getId());
            return;
        }
        if (Boolean.TRUE.equals(c.getRefunded()) && !Boolean.TRUE.equals(c.getPaid())) return;
        // Solo se nel frattempo il pagamento registrato non è cambiato
        Query query = new Query(Criteria.where("_id").is(event.comandId()).and("paymentIntentId").is(registered));
        PaymentJpa other = paymentService.otherValidPayment(event.comandId(), event.paymentRef()).orElse(null);
        if (other != null) {
            // Il cliente aveva pagato due volte ed è stato rimborsato il pagamento registrato: vale l'altro
            Update keep = new Update().set("paymentIntentId", other.externalRef())
                    .set("paymentAuthorized", PaymentService.STATUS_AUTHORIZED.equals(other.getStatus()));
            if (mongoTemplate.updateFirst(query, keep, COMAND_COLLECTION).getModifiedCount() > 0) {
                ErrorLog.logger.info("Comanda {}: rimborsato un pagamento, resta pagata con il pagamento {}", c.getId(), other.getId());
            }
            return;
        }
        // Rimborso totale: la comanda non risulta più pagata (un rimborso parziale mantiene paid)
        Update update = new Update().set("paid", false).set("refunded", true);
        if (mongoTemplate.updateFirst(query, update, COMAND_COLLECTION).getModifiedCount() == 0) return;
        mongoComandRepository.findById(event.comandId()).ifPresent(x -> sendPaidEvent(x, false));
    }

    /**
     * Autorizzazione (non incassata) annullata o scaduta per una comanda già partita come "pagata" (carta garantita):
     * la comanda non risulta più pagata online, va incassata in altro modo (o era stata annullata).
     * Le comande "su richiesta" rifiutate (paid = false) non vengono toccate, né quelle pagate con un altro pagamento
     * (paymentIntentId diverso: è stata annullata solo un'autorizzazione di troppo).
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onAuthorizationVoided(PaymentAuthorizationVoidedEvent event) {
        if (event.comandId() == null || event.comandId().isBlank()) return;
        Query query = new Query(Criteria.where("_id").is(event.comandId()).and("paymentAuthorized").is(true)
                .and("paid").is(true).and("paymentIntentId").is(event.paymentRef()));
        Update update = new Update().set("paid", false).set("paymentAuthorized", false).set("authorizationCanceled", true);
        if (mongoTemplate.updateFirst(query, update, COMAND_COLLECTION).getModifiedCount() == 0) return;
        mongoComandRepository.findById(event.comandId()).ifPresent(c -> {
            if (c.getStatus() != ComandStatus.DELETED) {
                ErrorLog.logger.warn("Comanda {} ({}): autorizzazione di {} cent annullata/scaduta ma ordine attivo: "
                        + "non risulta più pagato online", c.getId(), c.getStatus(), event.amountCents());
            }
            sendPaidEvent(c, false);
        });
    }

    /**
     * Il locale prende in carico la comanda (In preparazione / Completata, anche dalla cassa): si incassa
     * l'autorizzazione della carta. Asincrono: il cambio stato dello staff non aspetta Stripe. Idempotente (capture
     * con idempotency key; nessuna autorizzazione aperta = nulla da fare). Se fallisce ci riprova il job.
     */
    @Async
    @EventListener
    public void onComandAccepted(ComandStatusChangedEvent event) {
        if (event.newStatus() != ComandStatus.PROGRESS && event.newStatus() != ComandStatus.COMPLETED) return;
        try {
            paymentService.captureOnAcceptance(event.comandId());
        } catch (Exception e) {
            ErrorLog.logger.error("Errore incasso autorizzazione per comanda presa in carico {}", event.comandId(), e);
        }
    }

    @EventListener
    public void onComandStatusChanged(ComandStatusChangedEvent event) {
        if (event.newStatus() != ComandStatus.DELETED) return;
        try {
            paymentService.cancelOpenIntentsForComand(event.comandId());
        } catch (Exception e) {
            ErrorLog.logger.error("Errore annullamento intent per comanda eliminata {}", event.comandId(), e);
        }
    }

    private void sendPaidEvent(Comand c, boolean paid) {
        try {
            String json = String.format("{\"id\":\"%s\",\"status\":\"%s\",\"idAgency\":%d,\"paid\":%s}",
                    c.getId(), c.getStatus(), c.getIdAgency(), paid);
            orderUpdateProducer.sendUpdate(c.getIdAgency(), json);
        } catch (Exception e) {
            ErrorLog.logger.error("Errore invio kafka order event (pagamento) comandId={}", c.getId(), e);
        }
    }
}
