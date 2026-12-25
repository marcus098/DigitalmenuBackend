package com.modules.mainapp.payment.service;

import com.modules.common.utilities.LegacyJson;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.modules.authmodule.model.AgencyJpa;
import com.modules.common.finders.TableUtils;
import com.modules.common.logs.errorlog.ErrorLog;
import com.modules.common.model.Comand;
import com.modules.common.model.ComandFromTable;
import com.modules.common.model.ComandFromWaiter;
import com.modules.common.model.enums.ComandStatus;
import com.modules.mainapp.entitlement.EntitlementService;
import com.modules.mainapp.payment.ComandTotalCalculator;
import com.modules.mainapp.payment.dto.PaymentIntentResponse;
import com.modules.mainapp.payment.entity.AgencyPaymentAccountJpa;
import com.modules.mainapp.payment.entity.PaymentJpa;
import com.modules.mainapp.payment.entity.PaymentProvider;
import com.modules.mainapp.payment.repository.PaymentRepository;
import com.modules.mainapp.payment.stripe.StripeGateway;
import com.modules.mainapp.payment.sumup.SumUpCheckout;
import com.modules.mainapp.payment.sumup.SumUpException;
import com.modules.ordermodule.model.ComandJpa;
import com.modules.ordermodule.repository.MongoComandRepository;
import com.modules.ordermodule.service.ComandFlowRules;
import com.modules.ordermodule.service.ComandPaymentOperations;
import com.modules.ordermodule.service.ComandPaymentOperations.ItemsEditGuard;
import com.modules.servletconfiguration.security.AuthenticatedUserProvider;
import com.stripe.exception.SignatureVerificationException;
import com.stripe.model.Charge;
import com.stripe.model.Event;
import com.stripe.model.EventDataObjectDeserializer;
import com.stripe.model.PaymentIntent;
import com.stripe.model.StripeObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Pagamenti online delle comande, indipendenti dal provider: ogni locale incassa sul PROPRIO account Stripe o SumUp
 * (la piattaforma non tocca mai i soldi). Le operazioni presso il provider sono in {@link OnlinePaymentProvider},
 * le transizioni di stato (idempotenti) in {@link PaymentTransitions}.
 * <p>
 * Un pagamento resta legato al provider con cui è stato creato: cambiare provider attivo non impedisce incasso,
 * rimborso o webhook dei pagamenti già aperti.
 */
@Service
public class PaymentService implements ComandPaymentOperations {

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_COMPLETED = "COMPLETED";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_CANCELED = "CANCELED";
    public static final String STATUS_REFUNDED = "REFUNDED";
    public static final String STATUS_PARTIALLY_REFUNDED = "PARTIALLY_REFUNDED";
    /** Importo autorizzato (o, con SumUp, già addebitato) in attesa che il locale approvi l'ordine. */
    public static final String STATUS_AUTHORIZED = "AUTHORIZED";

    /** Stati di un pagamento ancora pagabile (riusabile o da annullare). */
    static final List<String> OPEN_STATUSES = List.of(STATUS_PENDING, STATUS_FAILED);
    /** Stati annullabili (incluse le autorizzazioni non ancora incassate). */
    static final List<String> CANCELABLE_STATUSES = List.of(STATUS_PENDING, STATUS_FAILED, STATUS_AUTHORIZED);
    /** Soldi del cliente già presi o bloccati sulla carta. */
    static final List<String> PAID_STATUSES = List.of(STATUS_COMPLETED, STATUS_PARTIALLY_REFUNDED, STATUS_AUTHORIZED);

    public static final String PAYMENTS_NOT_ACTIVE = "Pagamenti online non attivi per questo locale";
    public static final String CLOSED_AT_TILL = "Conto già chiuso in cassa";
    public static final String ALREADY_AUTHORIZED = "Pagamento già autorizzato per questo ordine: non serve pagare di nuovo";

    private static final ObjectMapper JSON = LegacyJson.newMapper();

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private AuthenticatedUserProvider authUserProvider;

    @Autowired
    private ComandTotalCalculator comandTotalCalculator;

    @Autowired
    private MongoComandRepository mongoComandRepository;

    @Autowired
    private TableUtils tableUtils;

    @Autowired
    private PaymentAccountService accountService;

    @Autowired(required = false)
    private EntitlementService entitlementService;

    @Autowired
    private PaymentTransitions transitions;

    @Autowired
    private CancellationRefunds cancellationRefunds;

    @Autowired
    private StripeGateway stripe;

    @Autowired
    private StripePaymentProvider stripeProvider;

    @Autowired
    private SumUpPaymentProvider sumupProvider;

    OnlinePaymentProvider providerFor(PaymentProvider p) {
        return p == PaymentProvider.SUMUP ? sumupProvider : stripeProvider;
    }

    OnlinePaymentProvider providerOf(PaymentJpa p) {
        return providerFor(p.getProvider());
    }

    /** Pagamenti online attivi per il locale (provider attivo con credenziali configurate). */
    public boolean isOnlinePaymentEnabled(long idAgency) {
        return accountService.isOnlinePaymentEnabled(idAgency);
    }

    /**
     * Crea (o riusa) il pagamento della comanda presso il provider attivo del locale. L'importo è SEMPRE calcolato
     * lato server.
     *
     * @param localname nome pubblico del locale (path della richiesta), usato per gli URL di ritorno
     * @throws ResponseStatusException 400 dati mancanti/importo non valido, 404 comanda/tavolo non del locale,
     *                                 409 comanda già pagata/eliminata, pagamenti non attivi o pagamento in corso
     * @throws IllegalStateException   credenziali non disponibili (→ 503)
     */
    public PaymentIntentResponse createIntent(long idAgency, String localname, Long idTable, String comandId, String currency) {
        if (comandId == null || comandId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "comandId obbligatorio");
        }

        Comand comand = mongoComandRepository.findById(comandId)
                .filter(c -> c.getIdAgency() != null && c.getIdAgency() == idAgency)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Comanda non trovata"));

        Long comandTable = tableOf(comand);
        if (idTable != null && idTable > 0) {
            if (comandTable == null || !comandTable.equals(idTable)
                    || tableUtils.findByIdAndIdAgencyAndDeleted(idTable, idAgency).isEmpty()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Comanda non trovata per questo tavolo");
            }
        }

        if (comand.getStatus() == ComandStatus.DELETED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Comanda annullata");
        }
        if (comand.getStatus() == ComandStatus.AWAIT_APPROVAL) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, Boolean.TRUE.equals(comand.getPaymentAuthorized())
                    ? "Pagamento già autorizzato: in attesa di conferma del locale"
                    : "Ordine in attesa di conferma del locale");
        }
        if (comand.getStatus() == ComandStatus.AWAIT_PAYMENT
                && ComandFlowRules.isPaymentExpired(comand.getCreatedAt(), LocalDateTime.now())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Tempo per il pagamento scaduto: ripeti l'ordine");
        }
        // Ordine nella riserva dello slot con prepagamento: va approvato dal locale prima dell'incasso definitivo
        boolean approvalRequired = comand.getStatus() == ComandStatus.AWAIT_PAYMENT
                && Boolean.TRUE.equals(comand.getApprovalRequired());
        if (Boolean.TRUE.equals(comand.getPaid()) || paymentRepository.existsByComandIdAndStatus(comandId, STATUS_COMPLETED)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Comanda già pagata");
        }
        if (comand.getCheckout() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, CLOSED_AT_TILL);
        }
        // Importo già bloccato sulla carta (la comanda potrebbe non risultare ancora pagata): mai un secondo pagamento
        if (paymentRepository.existsByComandIdAndStatus(comandId, STATUS_AUTHORIZED)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, ALREADY_AUTHORIZED);
        }

        PaymentProvider active = accountService.enabledProvider(idAgency);
        if (active == PaymentProvider.NONE) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, PAYMENTS_NOT_ACTIVE);
        }
        AgencyJpa agency = accountService.requireAgency(idAgency);
        OnlinePaymentProvider provider = providerFor(active);

        long amountCents = comandTotalCalculator.computeTotalCents(comandId);
        if (amountCents <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Importo non valido");
        }
        String cur = currency != null && !currency.isBlank() ? currency.toLowerCase() : "eur";

        OnlinePaymentProvider.IntentRequest req = new OnlinePaymentProvider.IntentRequest(idAgency,
                localname != null ? localname : agency.getName(), agency.getName(), comandId, comandTable,
                amountCents, cur, approvalRequired, paymentRepository.countByComandId(comandId));

        // Riusa un pagamento aperto compatibile (evita pagamenti multipli su reload della pagina); gli altri
        // (importo cambiato, account o provider cambiato) vengono annullati presso il rispettivo provider.
        List<PaymentJpa> open = paymentRepository.findByComandIdAndStatusInOrderByCreatedAtDesc(comandId, OPEN_STATUSES);
        Optional<PaymentJpa> reusable = open.stream()
                .filter(p -> p.getIdAgency() == idAgency && p.getAmountCents() == amountCents
                        && cur.equalsIgnoreCase(p.getCurrency()) && p.getProvider() == active
                        && provider.canReuse(p, req))
                .findFirst();
        cancelStale(open.stream().filter(p -> reusable.isEmpty() || p.getId() != reusable.get().getId()).toList());

        if (reusable.isPresent()) {
            PaymentJpa p = reusable.get();
            if (!STATUS_PENDING.equals(p.getStatus())) {
                // Un intent fallito (es. carta rifiutata) resta pagabile con un altro metodo. Update condizionale: se
                // nel frattempo è stato autorizzato, lo stato scritto dal webhook non va riportato indietro
                paymentRepository.updateStatusIfIn(p.getId(), List.of(STATUS_FAILED), STATUS_PENDING, LocalDateTime.now());
            }
            return provider.response(p, req);
        }
        return provider.create(req);
    }

    /**
     * Annulla i pagamenti aperti non più validi. Se il provider rifiuta l'annullamento (es. appena pagato e la notifica
     * non è ancora arrivata) NON crea un nuovo pagamento: 409, così il cliente non paga due volte.
     */
    private void cancelStale(List<PaymentJpa> stale) {
        for (PaymentJpa p : stale) {
            if (!providerOf(p).cancel(p)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Un pagamento per questa comanda è in corso: riprova tra qualche secondo");
            }
        }
    }

    /**
     * Comanda eliminata: chiede il rimborso di ciò che è già stato incassato e annulla i pagamenti ancora aperti o
     * autorizzati (best effort, errori solo loggati).
     */
    public void cancelOpenIntentsForComand(String comandId) {
        cancellationRefunds.request(comandId);
        if (!cancelOpenIntents(comandId)) {
            ErrorLog.logger.warn("Comanda {} eliminata ma un pagamento non è annullabile/rimborsabile (forse già pagato)", comandId);
        }
    }

    /**
     * Annulla i pagamenti aperti/autorizzati della comanda (Stripe: un'autorizzazione annullata non costa
     * commissioni; SumUp: un importo già addebitato viene rimborsato per intero).
     * @return false se almeno un pagamento non è annullabile (es. appena pagato) o il rimborso è fallito
     */
    @Override
    public boolean cancelOpenIntents(String comandId) {
        return cancelAll(comandId, CANCELABLE_STATUSES);
    }

    @Override
    public boolean cancelUnfinishedIntents(String comandId) {
        return cancelAll(comandId, OPEN_STATUSES);
    }

    @Override
    public boolean isPaidOrAuthorized(String comandId) {
        return comandId != null
                && !paymentRepository.findByComandIdAndStatusInOrderByCreatedAtDesc(comandId, PAID_STATUSES).isEmpty();
    }

    /**
     * Altro pagamento valido della comanda oltre a {@code paymentRef}, il più recente. NOT_SUPPORTED: è letto dopo il
     * commit del webhook, serve lo stato dei pagamenti com'è adesso.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Optional<PaymentJpa> otherValidPayment(String comandId, String paymentRef) {
        return paymentRepository.findByComandIdAndStatusInOrderByCreatedAtDesc(comandId, PAID_STATUSES).stream()
                .filter(p -> p.externalRef() != null && !p.externalRef().equals(paymentRef)).findFirst();
    }

    private boolean cancelAll(String comandId, List<String> statuses) {
        if (comandId == null) return true;
        boolean all = true;
        for (PaymentJpa p : paymentRepository.findByComandIdAndStatusInOrderByCreatedAtDesc(comandId, statuses)) {
            if (p.isRefundRequested()) continue; // già addebitato: se ne occupa CancellationRefunds
            try {
                if (!providerOf(p).cancel(p)) all = false;
            } catch (RuntimeException e) {
                ErrorLog.logger.error("Errore annullamento pagamento {} comanda {}", p.getId(), comandId, e);
                all = false;
            }
        }
        return all;
    }

    /**
     * Incassa l'importo autorizzato della comanda (ordine "su richiesta" approvato).
     * Stripe: capture (COMPLETED + paid arrivano dal webhook). SumUp: già addebitato, diventa subito COMPLETED.
     *
     * @return true se incassato (o già incassato), false se non c'è un'autorizzazione valida o il provider rifiuta
     */
    @Override
    public boolean captureAuthorized(String comandId) {
        if (comandId == null) return false;
        List<PaymentJpa> authorized = authorizedToCapture(comandId);
        if (authorized.isEmpty()) {
            return paymentRepository.existsByComandIdAndStatus(comandId, STATUS_COMPLETED);
        }
        PaymentJpa p = authorized.get(0);
        return providerOf(p).capture(p);
    }

    /**
     * Autorizzazioni aperte da incassare: solo quella registrata sulla comanda. Una appena arrivata e non ancora
     * registrata si incassa dopo la registrazione (PaymentEventsListener) o col job; una di troppo va annullata.
     */
    private List<PaymentJpa> authorizedToCapture(String comandId) {
        List<PaymentJpa> authorized = paymentRepository.findByComandIdAndStatusInOrderByCreatedAtDesc(
                comandId, List.of(STATUS_AUTHORIZED));
        if (authorized.isEmpty()) return authorized;
        Optional<Comand> c = mongoComandRepository.findById(comandId);
        return c.isEmpty() ? authorized
                : authorized.stream().filter(p -> Boolean.TRUE.equals(p.getCapturedUpfront()) || isRegistered(p, c.get())).toList();
    }

    /** È il pagamento con cui la comanda risulta pagata (o garantita). */
    private static boolean isRegistered(PaymentJpa p, Comand c) {
        return (Boolean.TRUE.equals(c.getPaid()) || Boolean.TRUE.equals(c.getPaymentAuthorized()))
                && p.externalRef() != null && p.externalRef().equals(c.getPaymentIntentId());
    }

    /**
     * Autorizzazione di troppo: la comanda è già pagata (o garantita) con un altro pagamento, oppure il conto è stato
     * chiuso in cassa. Va annullata, mai incassata. Un importo già addebitato (SumUp) non è un'autorizzazione.
     */
    static boolean isSurplus(PaymentJpa p, Comand c) {
        if (Boolean.TRUE.equals(p.getCapturedUpfront()) || isRegistered(p, c)) return false;
        return Boolean.TRUE.equals(c.getPaid()) || Boolean.TRUE.equals(c.getPaymentAuthorized()) || c.getCheckout() != null;
    }

    /** Non ancora presa in carico: gli ordini al tavolo nascono AWAIT, asporto e domicilio PENDING. */
    private static boolean neverAccepted(Comand c) {
        return c.getStatus() == ComandStatus.AWAIT || c.getStatus() == ComandStatus.PENDING;
    }

    /**
     * Autorizzazione appena arrivata per una comanda che non va più pagata. Comanda eliminata: si annulla tutto; già
     * pagata in altro modo: si annulla SOLO quella, il pagamento valido non viene toccato. Se il provider rifiuta ci
     * riprova il job. NOT_SUPPORTED: è chiamato dopo il commit del webhook, la cui transazione ormai conclusa
     * rifiuterebbe il cambio di stato del pagamento.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void cancelUnneededAuthorization(String comandId, String paymentRef) {
        if (comandId == null || paymentRef == null) return;
        Optional<Comand> c = mongoComandRepository.findById(comandId);
        if (c.isEmpty()) return;
        if (c.get().getStatus() == ComandStatus.DELETED) {
            cancelOpenIntentsForComand(comandId);
            return;
        }
        for (PaymentJpa p : paymentRepository.findByComandIdAndStatusInOrderByCreatedAtDesc(comandId, List.of(STATUS_AUTHORIZED))) {
            if (!paymentRef.equals(p.externalRef()) || !isSurplus(p, c.get())) continue;
            if (providerOf(p).cancel(p)) {
                ErrorLog.logger.info("Comanda {} già pagata in altro modo: autorizzazione {} annullata", comandId, p.getId());
            } else {
                ErrorLog.logger.error("Comanda {} già pagata in altro modo ma autorizzazione {} non annullata: ritenterà il job",
                        comandId, p.getId());
            }
        }
    }

    /**
     * Modifica delle righe della comanda: un importo già incassato (o addebitato subito da SumUp) o autorizzato non
     * viene mai toccato (il chiamante rifiuta la modifica); gli intent ancora aperti, calcolati sul vecchio totale,
     * vengono annullati (al prossimo pagamento se ne crea uno col totale nuovo).
     */
    @Override
    public ItemsEditGuard prepareForItemsEdit(String comandId) {
        if (comandId == null) return ItemsEditGuard.NONE;
        if (paymentRepository.existsByComandIdAndStatus(comandId, STATUS_COMPLETED)
                || paymentRepository.existsByComandIdAndStatus(comandId, STATUS_PARTIALLY_REFUNDED)) {
            return ItemsEditGuard.CAPTURED;
        }
        List<PaymentJpa> authorized = paymentRepository.findByComandIdAndStatusInOrderByCreatedAtDesc(
                comandId, List.of(STATUS_AUTHORIZED));
        if (!authorized.isEmpty()) {
            return authorized.stream().anyMatch(p -> Boolean.TRUE.equals(p.getCapturedUpfront()))
                    ? ItemsEditGuard.CAPTURED : ItemsEditGuard.AUTHORIZED;
        }
        for (PaymentJpa p : paymentRepository.findByComandIdAndStatusInOrderByCreatedAtDesc(comandId, OPEN_STATUSES)) {
            try {
                if (!providerOf(p).cancel(p)) return ItemsEditGuard.BUSY;
            } catch (RuntimeException e) {
                ErrorLog.logger.error("Errore annullamento pagamento {} prima della modifica della comanda {}", p.getId(), comandId, e);
                return ItemsEditGuard.BUSY;
            }
        }
        return ItemsEditGuard.NONE;
    }

    /**
     * Il locale ha preso in carico la comanda (PROGRESS/COMPLETED): incassa l'autorizzazione ancora aperta.
     * Gli ordini "su richiesta" sono già incassati all'approvazione (la capture è idempotente).
     *
     * @return true se incassato, in incasso o nulla da incassare
     */
    public boolean captureOnAcceptance(String comandId) {
        if (comandId == null) return true;
        if (authorizedToCapture(comandId).isEmpty()) return true;
        boolean ok = captureAuthorized(comandId);
        if (ok) ErrorLog.logger.info("Comanda {} presa in carico: autorizzazione incassata", comandId);
        else ErrorLog.logger.error("Comanda {} presa in carico ma incasso dell'autorizzazione non riuscito: ritenterà il job", comandId);
        return ok;
    }

    /** Dopo quanto un'autorizzazione non ancora incassata viene incassata comunque (carte online: valida 7 giorni). */
    public static final Duration AUTO_CAPTURE_AFTER = Duration.ofHours(12);

    /**
     * Job di sicurezza: autorizzazioni ferme da più di {@link #AUTO_CAPTURE_AFTER} (il locale non ha aggiornato lo
     * stato della comanda). Comanda attiva → incasso; eliminata o assente, o già pagata in altro modo → annullamento
     * (nessuna commissione); mai accettata e locale ora sospeso → annullamento: nessuno la servirà;
     * ancora in attesa di pagamento/approvazione → gestita dai job delle comande.
     *
     * @return numero di autorizzazioni incassate o annullate
     */
    public int settleStaleAuthorizations(LocalDateTime now) {
        int count = 0;
        for (PaymentJpa p : paymentRepository.findTop200ByStatusAndUpdatedAtLessThanEqualOrderByUpdatedAtAsc(
                STATUS_AUTHORIZED, now.minus(AUTO_CAPTURE_AFTER))) {
            if (p.isRefundRequested()) continue; // se ne occupa CancellationRefunds
            try {
                Optional<Comand> c = p.getComandId() != null ? mongoComandRepository.findById(p.getComandId()) : Optional.empty();
                if (c.isPresent() && ComandFlowRules.isWaitingStatus(c.get().getStatus())) continue;
                boolean done;
                if (c.isEmpty() || c.get().getStatus() == ComandStatus.DELETED || isSurplus(p, c.get())
                        || (neverAccepted(c.get()) && entitlementService != null && entitlementService.isBlocked(p.getIdAgency()))) {
                    done = providerOf(p).cancel(p);
                } else {
                    done = providerOf(p).capture(p);
                    if (done) ErrorLog.logger.info("Pagamento {} comanda {}: autorizzazione incassata automaticamente dopo {} ore",
                            p.getId(), p.getComandId(), AUTO_CAPTURE_AFTER.toHours());
                }
                if (done) count++;
                else ErrorLog.logger.error("Pagamento {} comanda {}: autorizzazione non incassata/annullata dal job",
                        p.getId(), p.getComandId());
            } catch (RuntimeException e) {
                ErrorLog.logger.error("Errore job autorizzazioni pagamento {}", p.getId(), e);
            }
        }
        return count;
    }

    /**
     * Annulla un'autorizzazione non ancora incassata (azione dello staff "Annulla pagamento"): nessun addebito per il
     * cliente e nessuna commissione. La comanda resta, ma non risulta più pagata online.
     *
     * @throws ResponseStatusException 404 non del locale, 409 non annullabile (già incassato: rimborso; ordine
     *                                 ancora da approvare: rifiuto)
     */
    public Map<String, Object> cancelAuthorization(long paymentId) {
        long idAgency = authUserProvider.getAgencyId();
        PaymentJpa p = paymentRepository.findByIdAndIdAgency(paymentId, idAgency)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Pagamento non trovato"));
        if (STATUS_CANCELED.equals(p.getStatus())) return Map.of("status", STATUS_CANCELED, "amountCents", p.getAmountCents());
        if (!STATUS_AUTHORIZED.equals(p.getStatus()) || Boolean.TRUE.equals(p.getCapturedUpfront())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Pagamento già incassato: si può solo rimborsare (la commissione non viene restituita)");
        }
        if (p.getComandId() != null) {
            Optional<Comand> c = mongoComandRepository.findById(p.getComandId());
            if (c.isPresent() && c.get().getStatus() == ComandStatus.AWAIT_APPROVAL) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Ordine da approvare: rifiutalo per annullare l'autorizzazione");
            }
        }
        if (!providerOf(p).cancel(p)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Il pagamento risulta già incassato o non annullabile: riprova tra qualche secondo o usa il rimborso");
        }
        return Map.of("status", STATUS_CANCELED, "amountCents", p.getAmountCents());
    }

    /** Pagamenti della comanda (del locale del chiamante), dal più recente. */
    public List<PaymentJpa> getPaymentsForComand(String comandId) {
        return paymentRepository.findByComandIdAndIdAgencyOrderByCreatedAtDesc(comandId, authUserProvider.getAgencyId());
    }

    /**
     * Rimborso (totale o parziale) di un pagamento del locale del chiamante, tramite il provider del pagamento.
     * Le commissioni del pagamento originale NON vengono restituite (Stripe; SumUp salvo rimborso prima del payout):
     * per un'autorizzazione non ancora incassata si usa {@link #cancelAuthorization} (gratis).
     */
    public Map<String, Object> refund(long paymentId, Long requestedCents) {
        long idAgency = authUserProvider.getAgencyId();
        PaymentJpa p = paymentRepository.findByIdAndIdAgency(paymentId, idAgency)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Pagamento non trovato"));
        if (STATUS_AUTHORIZED.equals(p.getStatus()) && !Boolean.TRUE.equals(p.getCapturedUpfront())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Pagamento non ancora incassato: usa Annulla pagamento (nessuna commissione)");
        }
        // SumUp, ordine su richiesta rifiutato: già addebitato, si può rimborsare a mano se quello automatico non riesce
        boolean upfrontToReturn = STATUS_AUTHORIZED.equals(p.getStatus()) && p.isRefundRequested();
        if (!STATUS_COMPLETED.equals(p.getStatus()) && !STATUS_PARTIALLY_REFUNDED.equals(p.getStatus()) && !upfrontToReturn) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Solo i pagamenti completati possono essere rimborsati");
        }
        long already = p.getRefundedCents() != null ? p.getRefundedCents() : 0;
        long remaining = p.getAmountCents() - already;
        long amount = requestedCents != null ? requestedCents : remaining;
        if (amount <= 0 || amount > remaining) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Importo rimborso non valido");
        }
        return providerOf(p).refund(p, amount);
    }

    // ── Webhook Stripe (per locale) ────────────────────────────────────────

    /**
     * Webhook Stripe dell'account del locale identificato da {@code webhookToken}, firmato con il suo webhook secret.
     * Idempotente (vedi {@link PaymentTransitions}).
     *
     * @throws SignatureVerificationException token sconosciuto, secret assente o firma non valida (→ 400)
     */
    @Transactional
    public void handleStripeWebhook(String webhookToken, String payload, String sigHeader) throws SignatureVerificationException {
        AgencyPaymentAccountJpa account = accountService.findByWebhookToken(webhookToken)
                .orElseThrow(() -> new SignatureVerificationException("Unknown webhook token", sigHeader));
        String secret = accountService.stripeWebhookSecret(account)
                .orElseThrow(() -> new SignatureVerificationException("Webhook secret not configured", sigHeader));
        Event event = stripe.constructEvent(payload, sigHeader, secret);
        processStripeEvent(account.getIdAgency(), event);
    }

    /** Visibile per i test: elabora un evento già verificato dell'account del locale idAgency. */
    void processStripeEvent(long idAgency, Event event) {
        switch (event.getType()) {
            case "payment_intent.succeeded" -> withIntent(idAgency, event, (p, pi) -> transitions.onSucceeded(p, pi.getAmount()));
            case "payment_intent.payment_failed" -> withIntent(idAgency, event, (p, pi) -> transitions.onFailed(p));
            case "payment_intent.amount_capturable_updated" -> withIntent(idAgency, event, (p, pi) -> {
                if (pi.getAmountCapturable() != null && pi.getAmountCapturable() > 0) {
                    transitions.onAuthorized(p, pi.getAmountCapturable(), false);
                }
            });
            case "payment_intent.canceled" -> withIntent(idAgency, event, (p, pi) -> transitions.onCanceled(p));
            case "charge.refunded" -> {
                if (deserialize(event) instanceof Charge charge && charge.getPaymentIntent() != null) {
                    findStripePayment(idAgency, charge.getPaymentIntent()).ifPresent(p -> transitions.onRefunded(p,
                            charge.getAmountRefunded() != null ? charge.getAmountRefunded() : 0,
                            Boolean.TRUE.equals(charge.getRefunded())));
                }
            }
            default -> { /* evento non gestito: 200 per non far ritentare Stripe */ }
        }
    }

    private interface IntentHandler {
        void handle(PaymentJpa p, PaymentIntent intent);
    }

    private void withIntent(long idAgency, Event event, IntentHandler handler) {
        if (!(deserialize(event) instanceof PaymentIntent pi) || pi.getId() == null) return;
        findStripePayment(idAgency, pi.getId()).ifPresentOrElse(p -> handler.handle(p, pi),
                () -> ErrorLog.logger.info("Stripe webhook: intent {} sconosciuto per il locale {}, ignorato", pi.getId(), idAgency));
    }

    /** Solo pagamenti del locale a cui appartiene il webhook (un account non può toccare i pagamenti di altri). */
    private Optional<PaymentJpa> findStripePayment(long idAgency, String intentId) {
        return paymentRepository.findByStripePaymentIntentId(intentId).filter(p -> p.getIdAgency() == idAgency);
    }

    static StripeObject deserialize(Event event) {
        EventDataObjectDeserializer deserializer = event.getDataObjectDeserializer();
        StripeObject obj = deserializer.getObject().orElse(null);
        if (obj == null) {
            // Versione API dell'evento diversa da quella della libreria: deserializza comunque
            try {
                obj = deserializer.deserializeUnsafe();
            } catch (Exception e) {
                throw new IllegalStateException("Impossibile deserializzare l'evento Stripe " + event.getId(), e);
            }
        }
        return obj;
    }

    // ── SumUp: webhook e sincronizzazione ──────────────────────────────────

    /**
     * Webhook SumUp (NON firmato, corpo {event_type, id}): il corpo serve solo a sapere QUALE checkout rileggere;
     * lo stato si legge sempre da SumUp con la chiave del locale. Token/checkout sconosciuti vengono ignorati.
     *
     * @throws SumUpException errore transitorio di SumUp (→ 5xx, SumUp ritenterà)
     */
    public void handleSumUpWebhook(String webhookToken, String body) throws SumUpException {
        Optional<AgencyPaymentAccountJpa> account = accountService.findByWebhookToken(webhookToken);
        if (account.isEmpty()) {
            ErrorLog.logger.info("SumUp webhook: token sconosciuto, ignorato");
            return;
        }
        String checkoutId;
        try {
            JsonNode n = JSON.readTree(body == null ? "" : body);
            checkoutId = n != null && n.hasNonNull("id") ? LegacyJson.text(n.get("id")) : null;
        } catch (Exception e) {
            ErrorLog.logger.info("SumUp webhook: corpo non valido, ignorato");
            return;
        }
        if (checkoutId == null || checkoutId.isBlank()) return;
        long idAgency = account.get().getIdAgency();
        Optional<PaymentJpa> payment = paymentRepository.findBySumupCheckoutId(checkoutId)
                .filter(p -> p.getIdAgency() == idAgency);
        if (payment.isEmpty()) {
            ErrorLog.logger.info("SumUp webhook: checkout {} sconosciuto per il locale {}, ignorato", checkoutId, idAgency);
            return;
        }
        try {
            sumupProvider.refresh(payment.get());
        } catch (SumUpException e) {
            if (e.isTransient()) throw e;
            ErrorLog.logger.warn("SumUp webhook: impossibile leggere il checkout {}: {}", checkoutId, e.getMessage());
        } catch (IllegalStateException e) {
            ErrorLog.logger.warn("SumUp webhook: checkout {} del locale {} non verificabile: {}", checkoutId, idAgency, e.getMessage());
        }
    }

    /**
     * Sincronizzazione richiesta dal cliente al ritorno dal checkout SumUp.
     *
     * @return {status: PENDING|PAID|FAILED|EXPIRED, comandId}
     * @throws ResponseStatusException 404 checkout non del locale, 409 SumUp non configurato, 502 errore SumUp
     */
    public Map<String, Object> syncSumUpCheckout(long idAgency, String checkoutId) {
        PaymentJpa p = paymentRepository.findBySumupCheckoutId(checkoutId)
                .filter(x -> x.getIdAgency() == idAgency)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Pagamento non trovato"));
        try {
            SumUpCheckout co = sumupProvider.refresh(p);
            return Map.of("status", co.normalizedStatus(), "comandId", p.getComandId() != null ? p.getComandId() : "");
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, PAYMENTS_NOT_ACTIVE);
        } catch (SumUpException e) {
            ErrorLog.logger.warn("SumUp sync: errore lettura checkout {}: {}", checkoutId, e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "SumUp non raggiungibile: riprova tra qualche secondo");
        }
    }

    // ── Utility / dashboard ────────────────────────────────────────────────

    static String shortId(String comandId) {
        int i = comandId.indexOf('_');
        String s = i > 0 ? comandId.substring(0, i) : comandId;
        return s.length() > 8 ? s.substring(0, 8) : s;
    }

    private static Long tableOf(Comand comand) {
        long t = -1;
        if (comand instanceof ComandFromWaiter w) t = w.getIdTable();
        else if (comand instanceof ComandFromTable ft) t = ft.getIdTable();
        else if (comand instanceof ComandJpa j && j.getIdTable() != null) t = j.getIdTable();
        return t > 0 ? t : null;
    }

    /** Pagamenti restituiti senza limit esplicito (anche senza periodo: niente più "tutto lo storico"). */
    public static final int DEFAULT_PAYMENTS_LIMIT = 500;
    public static final int MAX_PAYMENTS_LIMIT = 5000;

    /**
     * Pagamenti del locale dal più recente. from/to (giorni di calendario, estremi inclusi) vanno indicati
     * insieme, al massimo un anno; senza periodo si restituiscono gli ultimi {@code limit}.
     * created_at è un LocalDateTime nel fuso del server (Europe/Rome), quindi il giorno inizia a atStartOfDay().
     *
     * @throws IllegalArgumentException periodo o limite non validi (→ 400)
     */
    public List<PaymentJpa> getPaymentsForAgency(LocalDate from, LocalDate to, Integer limit) {
        if ((from == null) != (to == null)) throw new IllegalArgumentException("Indicare sia from che to");
        if (from != null && (to.isBefore(from) || from.plusYears(1).isBefore(to))) {
            throw new IllegalArgumentException("Intervallo non valido");
        }
        if (limit != null && (limit < 1 || limit > MAX_PAYMENTS_LIMIT)) {
            throw new IllegalArgumentException("limit deve essere tra 1 e " + MAX_PAYMENTS_LIMIT);
        }
        PageRequest page = PageRequest.of(0, limit != null ? limit : DEFAULT_PAYMENTS_LIMIT);
        long idAgency = authUserProvider.getAgencyId();
        if (from == null) return paymentRepository.findByIdAgencyOrderByCreatedAtDesc(idAgency, page);
        return paymentRepository.findByIdAgencyAndCreatedAtGreaterThanEqualAndCreatedAtLessThanOrderByCreatedAtDesc(
                idAgency, from.atStartOfDay(), to.plusDays(1).atStartOfDay(), page);
    }

    public long getTodayTotalCentsForAgency() {
        long idAgency = authUserProvider.getAgencyId();
        LocalDateTime startOfDay = LocalDate.now().atStartOfDay();
        LocalDateTime endOfDay = LocalDate.now().plusDays(1).atStartOfDay();
        // Incasso netto: completati + parzialmente rimborsati, al netto della quota rimborsata
        long total = 0;
        for (String status : List.of(STATUS_COMPLETED, STATUS_PARTIALLY_REFUNDED)) {
            total += paymentRepository.findByIdAgencyAndCreatedAtBetweenAndStatus(idAgency, startOfDay, endOfDay, status)
                    .stream().mapToLong(p -> p.getAmountCents() - (p.getRefundedCents() != null ? p.getRefundedCents() : 0))
                    .sum();
        }
        return total;
    }
}
