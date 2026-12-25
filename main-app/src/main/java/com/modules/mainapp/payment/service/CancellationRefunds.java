package com.modules.mainapp.payment.service;

import com.modules.common.logs.errorlog.ErrorLog;
import com.modules.common.model.Comand;
import com.modules.common.model.enums.ComandStatus;
import com.modules.mainapp.payment.RefundRequestedEvent;
import com.modules.mainapp.payment.entity.PaymentJpa;
import com.modules.mainapp.payment.entity.PaymentProvider;
import com.modules.mainapp.payment.repository.PaymentRepository;
import com.modules.ordermodule.repository.MongoComandRepository;
import com.modules.ordermodule.service.ComandStatusUpdater;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import static com.modules.mainapp.payment.service.PaymentService.PAID_STATUSES;

/**
 * Ordine annullato dopo l'incasso: i soldi del cliente tornano da soli, chiunque l'abbia annullato (personale o job) e
 * con qualsiasi provider, anche se il pagamento arriva dopo l'annullamento e anche se il locale è sospeso.
 * <p>
 * Non vale per gli ordini completati o chiusi in cassa, né per quelli annullati prima di questa regola: conta solo il
 * segno {@code refundOnCancel}, scritto sulla comanda insieme al passaggio a DELETED ({@link ComandStatusUpdater}).
 * <p>
 * La richiesta è scritta sul pagamento ({@code refund_requested_at}) una volta sola; ogni tentativo è prenotato con un
 * UPDATE condizionale, quindi più istanze o notifiche doppie non ne fanno partire due. Se il provider rifiuta l'ordine
 * resta annullato e si riprova a intervalli crescenti ({@link #RETRY_AFTER}); poi ci si ferma e resta {@code refundFailed}.
 */
@Component
public class CancellationRefunds {

    /** Attesa dopo ogni tentativo non riuscito: in tutto circa tre giorni (il saldo del locale può arrivare dopo). */
    static final List<Duration> RETRY_AFTER = List.of(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(15),
            Duration.ofHours(1), Duration.ofHours(3), Duration.ofHours(6), Duration.ofHours(12), Duration.ofHours(24), Duration.ofHours(24));
    static final int MAX_ATTEMPTS = RETRY_AFTER.size() + 1;
    /** Se il server si ferma durante l'ultimo tentativo, dopo quanto lo si considera non riuscito. */
    private static final Duration LAST_ATTEMPT_LEASE = Duration.ofMinutes(5);
    private static final int MAX_ERROR = 255;

    private final PaymentRepository paymentRepository;
    private final MongoComandRepository comandRepository;
    private final MongoTemplate mongoTemplate;
    private final StripePaymentProvider stripe;
    private final SumUpPaymentProvider sumup;
    private final ApplicationEventPublisher eventPublisher;

    public CancellationRefunds(PaymentRepository paymentRepository, MongoComandRepository comandRepository,
                               MongoTemplate mongoTemplate, StripePaymentProvider stripe, SumUpPaymentProvider sumup,
                               ApplicationEventPublisher eventPublisher) {
        this.paymentRepository = paymentRepository;
        this.comandRepository = comandRepository;
        this.mongoTemplate = mongoTemplate;
        this.stripe = stripe;
        this.sumup = sumup;
        this.eventPublisher = eventPublisher;
    }

    static boolean refundable(Comand c) {
        return c.getStatus() == ComandStatus.DELETED && Boolean.TRUE.equals(c.getRefundOnCancel()) && c.getCheckout() == null;
    }

    /**
     * Comanda annullata, o pagamento appena arrivato per una comanda già annullata: chiede il rimborso di ciò che è stato
     * incassato. Ripetibile. NOT_SUPPORTED: è chiamato anche dopo il commit del webhook, la cui transazione ormai conclusa
     * rifiuterebbe la scrittura.
     *
     * @return true se per questa comanda i soldi tornano da soli, false se il rimborso va valutato a mano
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public boolean request(String comandId) {
        if (comandId == null || comandId.isBlank()) return false;
        Comand c = comandRepository.findById(comandId).orElse(null);
        if (c == null || !refundable(c)) return false;
        if (paymentRepository.requestRefund(comandId, LocalDateTime.now()) > 0) {
            ErrorLog.logger.info("Comanda {} annullata dopo l'incasso: rimborso chiesto", comandId);
            try {
                syncComand(comandId);
                eventPublisher.publishEvent(new RefundRequestedEvent(comandId));
            } catch (RuntimeException e) {
                // La richiesta è già scritta: il primo tentativo lo fa il job, entro un minuto
                ErrorLog.logger.error("Comanda {}: rimborso chiesto ma primo tentativo non partito", comandId, e);
            }
        }
        return true;
    }

    /** Primo tentativo, appena chiesto: a parte, così chi annulla l'ordine non aspetta il provider. */
    @Async
    @EventListener
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void onRequested(RefundRequestedEvent event) {
        LocalDateTime now = LocalDateTime.now();
        for (PaymentJpa p : paymentRepository.findByComandIdAndStatusInOrderByCreatedAtDesc(event.comandId(), PAID_STATUSES)) {
            if (p.isRefundRequested()) attemptQuietly(p, now);
        }
    }

    /** Job: riprova i rimborsi chiesti e non riusciti, quando è il loro momento. @return tentativi fatti */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int retryDue(LocalDateTime now) {
        int done = 0;
        for (PaymentJpa p : paymentRepository
                .findTop100ByRefundNextAttemptAtLessThanEqualAndRefundFailedAtIsNullAndStatusInOrderByRefundNextAttemptAtAsc(now, PAID_STATUSES)) {
            if (attemptQuietly(p, now)) done++;
        }
        return done;
    }

    private boolean attemptQuietly(PaymentJpa p, LocalDateTime now) {
        try {
            return attempt(p, now);
        } catch (RuntimeException e) {
            // Database non raggiungibile: il tentativo resta prenotato e il job ripassa
            ErrorLog.logger.error("Errore rimborso pagamento {} comanda {}", p.getId(), p.getComandId(), e);
            return false;
        }
    }

    private boolean attempt(PaymentJpa p, LocalDateTime now) {
        Comand c = comandRepository.findById(p.getComandId()).orElse(null);
        if (c != null && !refundable(c)) {
            // Riaperta nel frattempo: niente da restituire
            paymentRepository.dropRefundRequest(p.getId());
            syncComand(p.getComandId());
            return false;
        }
        int done = p.getRefundAttempts();
        if (done >= MAX_ATTEMPTS) {
            giveUp(p, p.getRefundError(), now);
            return false;
        }
        Duration next = done < RETRY_AFTER.size() ? RETRY_AFTER.get(done) : LAST_ATTEMPT_LEASE;
        if (paymentRepository.claimRefundAttempt(p.getId(), done, now, now.plus(next)) == 0) return false;
        int attempt = done + 1;
        try {
            if (c == null) throw new IllegalStateException("Comanda non trovata");
            (p.getProvider() == PaymentProvider.SUMUP ? sumup : stripe).refundRemaining(p, attempt);
            ErrorLog.logger.info("Pagamento {} comanda {} annullata: rimborsato al tentativo {}", p.getId(), p.getComandId(), attempt);
        } catch (RuntimeException e) {
            String reason = e instanceof ResponseStatusException r && r.getReason() != null ? r.getReason() : String.valueOf(e.getMessage());
            if (reason.length() > MAX_ERROR) reason = reason.substring(0, MAX_ERROR);
            if (attempt >= MAX_ATTEMPTS) {
                giveUp(p, reason, now);
            } else {
                paymentRepository.setRefundError(p.getId(), reason, null);
                ErrorLog.logger.warn("Pagamento {} comanda {} annullata: rimborso non riuscito (tentativo {} di {}), si riprova: {}",
                        p.getId(), p.getComandId(), attempt, MAX_ATTEMPTS, reason);
            }
        }
        return true;
    }

    private void giveUp(PaymentJpa p, String reason, LocalDateTime now) {
        paymentRepository.setRefundError(p.getId(), reason, now);
        ErrorLog.logger.error("RIMBORSO NON RIUSCITO del pagamento {} (locale {}, comanda {}) dopo {} tentativi: va fatto a mano. Causa: {}",
                p.getId(), p.getIdAgency(), p.getComandId(), MAX_ATTEMPTS, reason);
        syncComand(p.getComandId());
    }

    /** Riporta sulla comanda (refundRequested, refundFailed) come sono i rimborsi dei suoi pagamenti. */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void syncComand(String comandId) {
        List<PaymentJpa> paid = paymentRepository.findByComandIdAndStatusInOrderByCreatedAtDesc(comandId, PAID_STATUSES);
        mongoTemplate.updateFirst(new Query(Criteria.where("_id").is(comandId)), new Update()
                .set("refundRequested", paid.stream().anyMatch(PaymentJpa::isRefundRequested))
                .set("refundFailed", paid.stream().anyMatch(PaymentJpa::isRefundFailed)), ComandStatusUpdater.COLLECTION);
    }
}
