package com.modules.mainapp.payment.service;

import com.modules.common.model.ComandCheckout;
import com.modules.common.model.enums.ComandStatus;
import com.modules.mainapp.entitlement.EntitlementService;
import com.modules.mainapp.payment.PaymentAuthorizationVoidedEvent;
import com.modules.mainapp.payment.PaymentAuthorizedEvent;
import com.modules.mainapp.payment.PaymentCompletedEvent;
import com.modules.mainapp.payment.PaymentRefundedEvent;
import com.modules.mainapp.payment.entity.PaymentJpa;
import com.modules.mainapp.payment.entity.PaymentProvider;
import com.modules.mainapp.payment.job.PaymentReconciliationJob;
import com.modules.mainapp.payment.listener.PaymentEventsListener;
import com.modules.mainapp.payment.stripe.StripeCredentials;
import com.modules.ordermodule.event.ComandCreatedEvent;
import com.modules.ordermodule.event.ComandStatusChangedEvent;
import com.modules.ordermodule.kafka.OrderUpdateProducer;
import com.modules.ordermodule.repository.MongoComandReadRepository;
import com.modules.ordermodule.service.ComandPaymentOperations;
import com.modules.ordermodule.service.ComandStatusUpdater;
import com.modules.ordermodule.service.FakeComandCollection;
import com.modules.ordermodule.service.OrderComandService;
import com.modules.servletconfiguration.security.AuthenticatedUserProvider;
import com.stripe.model.PaymentIntent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.modules.mainapp.payment.service.PaymentTestSupport.event;
import static com.modules.mainapp.payment.service.PaymentTestSupport.stripePayment;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * "Paga online" facoltativo con Stripe: la carta viene autorizzata per una comanda già partita. Dal webhook alla
 * comanda con servizi e listener veri; finti solo database e Stripe. Il cliente non deve mai pagare due volte.
 */
class OptionalOnlinePaymentTest {

    private final StripeCredentials creds = new StripeCredentials(7, "sk_test_x", "acct_own");
    private final List<PaymentJpa> payments = new ArrayList<>();
    private PaymentTestSupport t;
    private OrderUpdateProducer kafka;
    private PaymentEventsListener listener;
    private OrderComandService orders;
    private PaymentReconciliationJob reconciliation;
    private FakeComandCollection comand;
    /** MongoDB fermo: gli eventi pubblicati si perdono, come dopo il commit del webhook. */
    private boolean mongoDown;

    @BeforeEach
    void setUp() throws Exception {
        t = new PaymentTestSupport();
        kafka = mock(OrderUpdateProducer.class);
        AuthenticatedUserProvider auth = mock(AuthenticatedUserProvider.class);
        when(auth.getAgencyId()).thenReturn(7L);
        ReflectionTestUtils.setField(t.service, "authUserProvider", auth);
        when(t.accounts.stripeCredentials(7L)).thenReturn(Optional.of(creds));
        when(t.accounts.enabledProvider(7L)).thenReturn(PaymentProvider.STRIPE);
        when(t.stripe.cancelPaymentIntent(any(), any())).thenAnswer(i -> intent(i.getArgument(1), "canceled"));
        when(t.stripe.capturePaymentIntent(any(), any(), any())).thenAnswer(i -> intent(i.getArgument(1), "succeeded"));
        paymentsTable();
        doAnswer(i -> { dispatch(i.getArgument(0)); return null; }).when(t.publisher).publishEvent(any(Object.class));
    }

    private static PaymentIntent intent(String id, String status) {
        PaymentIntent pi = new PaymentIntent();
        pi.setId(id);
        pi.setStatus(status);
        return pi;
    }

    /** Tabella payments in memoria: le transizioni condizionali cambiano una riga solo dallo stato di partenza giusto. */
    private void paymentsTable() {
        when(t.repo.findByStripePaymentIntentId(any())).thenAnswer(i -> payments.stream()
                .filter(p -> p.getStripePaymentIntentId().equals(i.getArgument(0))).findFirst());
        when(t.repo.findByIdAndIdAgency(anyLong(), eq(7L))).thenAnswer(i -> payments.stream()
                .filter(p -> p.getId() == (Long) i.getArgument(0)).findFirst());
        when(t.repo.findByComandIdAndStatusInOrderByCreatedAtDesc(eq("cmd_1"), anyCollection())).thenAnswer(i ->
                payments.reversed().stream().filter(p -> ((Collection<?>) i.getArgument(1)).contains(p.getStatus())).toList());
        when(t.repo.existsByComandIdAndStatus(eq("cmd_1"), any())).thenAnswer(i ->
                payments.stream().anyMatch(p -> p.getStatus().equals(i.getArgument(1))));
        when(t.repo.findTop200ByStatusAndUpdatedAtLessThanEqualOrderByUpdatedAtAsc(any(), any())).thenAnswer(i ->
                payments.stream().filter(p -> p.getStatus().equals(i.getArgument(0))).toList());
        when(t.repo.findByStatusInAndUpdatedAtBetweenOrderByUpdatedAtAsc(anyCollection(), any(), any())).thenAnswer(i ->
                payments.stream().filter(p -> ((Collection<?>) i.getArgument(0)).contains(p.getStatus())
                        && !p.getUpdatedAt().isBefore(i.getArgument(1)) && !p.getUpdatedAt().isAfter(i.getArgument(2))).toList());
        when(t.repo.updateStatusIfIn(anyLong(), anyCollection(), any(), any())).thenAnswer(i ->
                transition(i.getArgument(0), i.getArgument(1), i.getArgument(2)));
        when(t.repo.authorizeIfIn(anyLong(), anyCollection(), any(), anyBoolean(), any())).thenAnswer(i ->
                transition(i.getArgument(0), i.getArgument(1), i.getArgument(2)));
    }

    private int transition(long id, Collection<String> from, String to) {
        synchronized (payments) {
            PaymentJpa p = payments.stream().filter(x -> x.getId() == id).findFirst().orElseThrow();
            if (!from.contains(p.getStatus())) return 0;
            p.setStatus(to);
            return 1;
        }
    }

    private void dispatch(Object e) {
        if (mongoDown) return;
        switch (e) {
            case PaymentAuthorizedEvent a -> listener.onPaymentAuthorized(a);
            case PaymentCompletedEvent c -> listener.onPaymentCompleted(c);
            case PaymentAuthorizationVoidedEvent v -> listener.onAuthorizationVoided(v);
            case PaymentRefundedEvent r -> listener.onPaymentRefunded(r);
            default -> { }
        }
    }

    private void comandIs(ComandStatus status) {
        comand = new FakeComandCollection("cmd_1", 7L, status);
        when(t.comands.findById("cmd_1")).thenAnswer(i -> Optional.of(comand.read()));
        MongoComandReadRepository reads = mock(MongoComandReadRepository.class);
        when(reads.findById("cmd_1")).thenAnswer(i -> Optional.of(comand.read()));
        orders = new OrderComandService();
        ReflectionTestUtils.setField(orders, "mongoComandReadRepository", reads);
        ReflectionTestUtils.setField(orders, "mongoTemplate", comand.mongo);
        ReflectionTestUtils.setField(orders, "statusUpdater", new ComandStatusUpdater(comand.mongo));
        ReflectionTestUtils.setField(orders, "eventPublisher", t.publisher);
        ReflectionTestUtils.setField(orders, "orderUpdateProducer", kafka);
        ReflectionTestUtils.setField(orders, "paymentOperations",
                new StaticListableBeanFactory(Map.of("payments", t.service)).getBeanProvider(ComandPaymentOperations.class));
        listener = new PaymentEventsListener(comand.mongo, t.comands, kafka, t.service, orders);
        reconciliation = new PaymentReconciliationJob(t.repo, comand.mongo, listener);
    }

    private PaymentJpa payment(int n, String status) {
        PaymentJpa p = stripePayment(status);
        p.setId(n);
        p.setStripePaymentIntentId("pi_" + n);
        ReflectionTestUtils.setField(p, "updatedAt", LocalDateTime.now());
        payments.add(p);
        return p;
    }

    private void cardAuthorized(int n) {
        t.service.processStripeEvent(7, event("payment_intent.amount_capturable_updated", "{\"id\":\"pi_" + n
                + "\",\"object\":\"payment_intent\",\"amount\":1500,\"amount_capturable\":1500,\"status\":\"requires_capture\"}"));
    }

    private void captureConfirmed(int n) {
        t.service.processStripeEvent(7, event("payment_intent.succeeded",
                "{\"id\":\"pi_" + n + "\",\"object\":\"payment_intent\",\"amount\":1500}"));
    }

    private void refunded(int n) {
        t.service.processStripeEvent(7, event("charge.refunded", "{\"id\":\"ch_" + n + "\",\"object\":\"charge\","
                + "\"payment_intent\":\"pi_" + n + "\",\"amount\":1500,\"amount_refunded\":1500,\"refunded\":true}"));
    }

    private void staffSets(ComandStatus from, ComandStatus to) {
        comand.set("status", to.name());
        ComandStatusChangedEvent e = new ComandStatusChangedEvent("cmd_1", "7", from, to);
        listener.onComandAccepted(e);
        listener.onComandStatusChanged(e);
    }

    private void assertPaidWith(int n, boolean stillAuthorized) {
        assertEquals(true, comand.get("paid"));
        assertEquals(stillAuthorized, comand.get("paymentAuthorized"));
        assertEquals("pi_" + n, comand.get("paymentIntentId"));
    }

    private void verifyCaptured(int n, int times) throws Exception {
        verify(t.stripe, times(times)).capturePaymentIntent(eq(creds), eq("pi_" + n), any());
    }

    private void verifyCanceled(int n, int times) throws Exception {
        verify(t.stripe, times(times)).cancelPaymentIntent(creds, "pi_" + n);
    }

    // ── Ordine in attesa in cucina ───────────────────────────────────────────

    @Test
    void waitingOrderBecomesPaidAndIsCapturedOnlyWhenAccepted() throws Exception {
        comandIs(ComandStatus.AWAIT);
        payment(1, PaymentService.STATUS_PENDING);

        cardAuthorized(1);

        assertPaidWith(1, true);
        assertNotNull(comand.get("paidAt"));
        assertEquals("AWAIT", comand.get("status"), "la comanda era già partita: non cambia stato");
        verify(kafka).sendUpdate(eq(7L), contains("\"paid\":true"));
        verifyCaptured(1, 0);

        staffSets(ComandStatus.AWAIT, ComandStatus.PROGRESS);
        verifyCaptured(1, 1);
        captureConfirmed(1);
        assertPaidWith(1, false);
        verifyCanceled(1, 0);
    }

    // ── Già in lavorazione o completato ─────────────────────────────────────

    @Test
    void orderAlreadyInProgressOrCompletedIsCapturedImmediately() throws Exception {
        for (ComandStatus s : List.of(ComandStatus.PROGRESS, ComandStatus.COMPLETED)) {
            setUp();
            payments.clear();
            comandIs(s);
            payment(1, PaymentService.STATUS_PENDING);

            cardAuthorized(1);

            assertPaidWith(1, true);
            verifyCaptured(1, 1);
            verifyCanceled(1, 0);
        }
    }

    @Test
    void failedImmediateCaptureLeavesTheOrderPaidAndTheJobRetries() throws Exception {
        comandIs(ComandStatus.PROGRESS);
        payment(1, PaymentService.STATUS_PENDING);
        doThrow(new RuntimeException("stripe down")).doAnswer(i -> intent("pi_1", "succeeded"))
                .when(t.stripe).capturePaymentIntent(any(), any(), any());

        cardAuthorized(1);
        assertPaidWith(1, true);

        assertEquals(1, t.service.settleStaleAuthorizations(LocalDateTime.now()));
        verifyCaptured(1, 2);
    }

    // ── Già pagato: si annulla solo l'autorizzazione appena arrivata ────────

    @Test
    void orderAlreadyClosedAtTheTillVoidsTheAuthorization() throws Exception {
        comandIs(ComandStatus.COMPLETED);
        comand.set("checkout", new ComandCheckout());
        PaymentJpa p = payment(1, PaymentService.STATUS_PENDING);

        cardAuthorized(1);

        verifyCanceled(1, 1);
        verifyCaptured(1, 0);
        assertEquals(PaymentService.STATUS_CANCELED, p.getStatus());
        assertNull(comand.get("paid"), "resta l'incasso di cassa: non risulta pagata online");
        verifyNoInteractions(kafka);
    }

    @Test
    void secondAuthorizationIsVoidedAndTheGoodOneSurvives() throws Exception {
        comandIs(ComandStatus.PENDING);
        PaymentJpa good = payment(1, PaymentService.STATUS_PENDING);
        PaymentJpa surplus = payment(2, PaymentService.STATUS_PENDING);
        cardAuthorized(1);

        cardAuthorized(2);

        verifyCanceled(2, 1);
        verifyCanceled(1, 0);
        assertEquals(PaymentService.STATUS_CANCELED, surplus.getStatus());
        assertEquals(PaymentService.STATUS_AUTHORIZED, good.getStatus());
        // L'evento di annullamento del pagamento di troppo non deve togliere "pagata" alla comanda
        assertPaidWith(1, true);
        verify(kafka, never()).sendUpdate(anyLong(), contains("\"paid\":false"));

        staffSets(ComandStatus.PENDING, ComandStatus.PROGRESS);
        verifyCaptured(1, 1);
        verifyCaptured(2, 0);
    }

    @Test
    void surplusThatStripeCouldNotVoidIsNeverCapturedAndTheJobVoidsIt() throws Exception {
        comandIs(ComandStatus.PENDING);
        PaymentJpa good = payment(1, PaymentService.STATUS_PENDING);
        PaymentJpa surplus = payment(2, PaymentService.STATUS_PENDING);
        cardAuthorized(1);
        doThrow(new RuntimeException("stripe down")).doAnswer(i -> intent("pi_2", "canceled"))
                .when(t.stripe).cancelPaymentIntent(any(), any());

        cardAuthorized(2);
        assertEquals(PaymentService.STATUS_AUTHORIZED, surplus.getStatus());

        staffSets(ComandStatus.PENDING, ComandStatus.PROGRESS); // la più recente è quella di troppo
        captureConfirmed(1);
        assertEquals(PaymentService.STATUS_COMPLETED, good.getStatus());

        assertEquals(1, t.service.settleStaleAuthorizations(LocalDateTime.now()));
        assertEquals(PaymentService.STATUS_CANCELED, surplus.getStatus());
        verifyCaptured(1, 1);
        verifyCaptured(2, 0);
        assertPaidWith(1, false);
    }

    @Test
    void authorizationNotYetRecordedIsNotCapturedWhileTheBillIsClosedAtTheTill() throws Exception {
        // La cassa chiude il conto (COMPLETED) tra il commit del webhook e la registrazione sulla comanda
        comandIs(ComandStatus.COMPLETED);
        payment(1, PaymentService.STATUS_AUTHORIZED);

        listener.onComandAccepted(new ComandStatusChangedEvent("cmd_1", "7", ComandStatus.AWAIT, ComandStatus.COMPLETED));
        verifyCaptured(1, 0);

        comand.set("checkout", new ComandCheckout());
        listener.onPaymentAuthorized(new PaymentAuthorizedEvent("cmd_1", "7", 1500, "pi_1"));
        verifyCaptured(1, 0);
        verifyCanceled(1, 1);
    }

    // ── Annullato ────────────────────────────────────────────────────────────

    @Test
    void canceledOrderVoidsTheAuthorization() throws Exception {
        comandIs(ComandStatus.DELETED);
        PaymentJpa p = payment(1, PaymentService.STATUS_PENDING);

        cardAuthorized(1);

        verifyCanceled(1, 1);
        verifyCaptured(1, 0);
        assertEquals(PaymentService.STATUS_CANCELED, p.getStatus());
        assertNull(comand.get("paid"));
    }

    // ── Locale sospeso ───────────────────────────────────────────────────────

    @Test
    void suspendedVenueReleasesTheCardOfOrdersNobodyAccepted() throws Exception {
        for (ComandStatus s : List.of(ComandStatus.AWAIT, ComandStatus.PENDING, ComandStatus.PROGRESS)) {
            for (boolean suspended : List.of(true, false)) {
                setUp();
                payments.clear();
                comandIs(s);
                PaymentJpa p = payment(1, PaymentService.STATUS_AUTHORIZED);
                comand.set("paid", true).set("paymentAuthorized", true).set("paymentIntentId", "pi_1");
                EntitlementService entitlements = mock(EntitlementService.class);
                when(entitlements.isBlocked(7L)).thenReturn(suspended);
                ReflectionTestUtils.setField(t.service, "entitlementService", entitlements);

                assertEquals(1, t.service.settleStaleAuthorizations(LocalDateTime.now()));

                // già in cucina: il cibo è stato servito, si incassa come sempre
                boolean released = suspended && s != ComandStatus.PROGRESS;
                verifyCanceled(1, released ? 1 : 0);
                verifyCaptured(1, released ? 0 : 1);
                assertEquals(!released, comand.get("paid"));
                if (released) assertEquals(PaymentService.STATUS_CANCELED, p.getStatus());
            }
        }
    }

    // ── Notifiche ripetute e contemporanee ───────────────────────────────────

    @Test
    void repeatedNotificationsChangeNothing() throws Exception {
        comandIs(ComandStatus.PROGRESS);
        payment(1, PaymentService.STATUS_PENDING);

        cardAuthorized(1);
        cardAuthorized(1);
        listener.onPaymentAuthorized(new PaymentAuthorizedEvent("cmd_1", "7", 1500, "pi_1")); // evento interno ripetuto

        assertPaidWith(1, true);
        verifyCaptured(1, 1);
        verifyCanceled(1, 0);
        verify(kafka, times(1)).sendUpdate(eq(7L), contains("\"paid\":true"));
    }

    @Test
    void simultaneousAuthorizationsKeepExactlyOne() throws Exception {
        for (int round = 0; round < 50; round++) {
            setUp();
            payments.clear();
            comandIs(ComandStatus.PENDING);
            payment(1, PaymentService.STATUS_AUTHORIZED);
            payment(2, PaymentService.STATUS_AUTHORIZED);
            CountDownLatch start = new CountDownLatch(1);
            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                List<Future<?>> runs = new ArrayList<>();
                for (int n = 1; n <= 2; n++) {
                    PaymentAuthorizedEvent e = new PaymentAuthorizedEvent("cmd_1", "7", 1500, "pi_" + n);
                    runs.add(pool.submit(() -> { start.await(); listener.onPaymentAuthorized(e); return null; }));
                }
                start.countDown();
                for (Future<?> f : runs) f.get(10, TimeUnit.SECONDS);
            }
            int kept = "pi_1".equals(comand.get("paymentIntentId")) ? 1 : 2;
            assertPaidWith(kept, true);
            verifyCanceled(kept, 0);
            verifyCanceled(3 - kept, 1);
        }
    }

    // ── Secondo tentativo di pagamento ───────────────────────────────────────

    @Test
    void secondAttemptIsRefusedWhileTheCardIsAuthorized() throws Exception {
        comandIs(ComandStatus.PENDING);
        payment(1, PaymentService.STATUS_AUTHORIZED); // la comanda potrebbe non risultare ancora pagata

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> t.service.createIntent(7, "pizzeria", null, "cmd_1", "eur"));

        assertEquals(409, e.getStatusCode().value());
        assertEquals(PaymentService.ALREADY_AUTHORIZED, e.getReason());
        verify(t.stripe, never()).createPaymentIntent(any(), any(), any());
    }

    @Test
    void billClosedAtTheTillCannotBePaidOnline() throws Exception {
        comandIs(ComandStatus.COMPLETED);
        comand.set("checkout", new ComandCheckout());

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> t.service.createIntent(7, "pizzeria", null, "cmd_1", "eur"));

        assertEquals(409, e.getStatusCode().value());
        assertEquals(PaymentService.CLOSED_AT_TILL, e.getReason());
        verify(t.stripe, never()).createPaymentIntent(any(), any(), any());
    }

    @Test
    void closingTheBillVoidsOnlyUnfinishedPayments() throws Exception {
        comandIs(ComandStatus.COMPLETED);
        payment(1, PaymentService.STATUS_AUTHORIZED);
        payment(2, PaymentService.STATUS_PENDING);

        assertTrue(t.service.cancelUnfinishedIntents("cmd_1"));

        verifyCanceled(1, 0);
        verifyCanceled(2, 1);
    }

    @Test
    void retryAfterADeclinedCardDoesNotOverwriteANewerStatus() {
        comandIs(ComandStatus.PENDING);
        PaymentJpa p = payment(1, PaymentService.STATUS_FAILED);
        p.setStripeClientSecret("secret");
        when(t.accounts.requireAgency(7L)).thenReturn(new com.modules.authmodule.model.AgencyJpa("Pizzeria", "pizzeria", "", ""));

        t.service.createIntent(7, "pizzeria", null, "cmd_1", "eur");

        // Mai un salvataggio dell'intera riga letta prima: cancellerebbe un'autorizzazione arrivata nel frattempo
        verify(t.repo, never()).save(any());
        assertEquals(PaymentService.STATUS_PENDING, p.getStatus());
    }

    // ── Annullo e rimborso ───────────────────────────────────────────────────

    @Test
    void staffCanVoidBeforeTheCaptureAndTheCustomerCanPayAgain() throws Exception {
        comandIs(ComandStatus.PENDING);
        payment(1, PaymentService.STATUS_PENDING);
        cardAuthorized(1);

        t.service.cancelAuthorization(1);

        assertEquals(false, comand.get("paid"));
        assertEquals(true, comand.get("authorizationCanceled"));
        payment(2, PaymentService.STATUS_PENDING);
        cardAuthorized(2);
        assertPaidWith(2, true);
        verifyCanceled(2, 0);
    }

    @Test
    void deletingThePaidOrderVoidsTheAuthorization() throws Exception {
        comandIs(ComandStatus.PENDING);
        payment(1, PaymentService.STATUS_PENDING);
        cardAuthorized(1);

        staffSets(ComandStatus.PENDING, ComandStatus.DELETED);

        verifyCanceled(1, 1);
        verifyCaptured(1, 0);
        assertEquals(false, comand.get("paid"));
    }

    @Test
    void fullRefundAfterTheCaptureUnmarksTheOrder() {
        comandIs(ComandStatus.PROGRESS);
        payment(1, PaymentService.STATUS_PENDING);
        cardAuthorized(1);
        captureConfirmed(1);

        refunded(1);

        assertEquals(false, comand.get("paid"));
        assertEquals(true, comand.get("refunded"));
    }

    @Test
    void refundOfTheDuplicateLeavesTheOrderPaid() {
        comandIs(ComandStatus.COMPLETED);
        payment(1, PaymentService.STATUS_COMPLETED);
        payment(2, PaymentService.STATUS_COMPLETED);
        comand.set("paid", true).set("paymentIntentId", "pi_1").set("paymentAuthorized", false);

        refunded(2);

        assertPaidWith(1, false);
        assertNull(comand.get("refunded"));
        verifyNoInteractions(kafka);
    }

    @Test
    void refundOfTheRecordedPaymentKeepsTheOrderPaidWithTheOtherOne() {
        comandIs(ComandStatus.COMPLETED);
        payment(1, PaymentService.STATUS_COMPLETED);
        payment(2, PaymentService.STATUS_COMPLETED);
        comand.set("paid", true).set("paymentIntentId", "pi_1").set("paymentAuthorized", false);

        refunded(1);
        assertPaidWith(2, false);

        refunded(2); // non ne resta nessuno
        assertEquals(false, comand.get("paid"));
        assertEquals(true, comand.get("refunded"));
        verify(kafka, times(1)).sendUpdate(eq(7L), contains("\"paid\":false"));
    }

    @Test
    void orderPaidAgainAfterARefundCanBeRefundedAgain() {
        comandIs(ComandStatus.COMPLETED);
        payment(1, PaymentService.STATUS_PENDING);
        captureConfirmed(1);
        refunded(1);
        payment(2, PaymentService.STATUS_PENDING);

        captureConfirmed(2);
        assertPaidWith(2, false);
        assertEquals(false, comand.get("refunded"));

        refunded(2);
        assertEquals(false, comand.get("paid"));
        assertEquals(true, comand.get("refunded"));
    }

    // ── MongoDB fermo quando arriva la notifica ──────────────────────────────

    private LocalDateTime inOneMinute() {
        return LocalDateTime.now().plusMinutes(1);
    }

    @Test
    void lostUpdatesAreRepeatedOnceForEveryPaymentStatus() throws Exception {
        comandIs(ComandStatus.PROGRESS);
        payment(1, PaymentService.STATUS_PENDING);
        mongoDown = true;
        cardAuthorized(1);
        cardAuthorized(1); // Stripe ripete la notifica: il pagamento ha già cambiato stato, non riparte niente
        assertNull(comand.get("paid"));
        mongoDown = false;

        assertEquals(1, reconciliation.reconcile(inOneMinute()));
        assertPaidWith(1, true);
        verifyCaptured(1, 1);
        assertEquals(0, reconciliation.reconcile(inOneMinute()), "già allineata: niente da ripetere");

        mongoDown = true;
        captureConfirmed(1);
        mongoDown = false;
        assertEquals(1, reconciliation.reconcile(inOneMinute()));
        assertPaidWith(1, false);

        mongoDown = true;
        refunded(1);
        mongoDown = false;
        assertEquals(1, reconciliation.reconcile(inOneMinute()));
        assertEquals(0, reconciliation.reconcile(inOneMinute()));
        assertEquals(false, comand.get("paid"));
        assertEquals(true, comand.get("refunded"));

        verifyCaptured(1, 1);
        verifyCanceled(1, 0);
    }

    @Test
    void lostVoidIsRepeatedSoTheOrderIsNotServedForFree() {
        comandIs(ComandStatus.PENDING);
        payment(1, PaymentService.STATUS_PENDING);
        cardAuthorized(1);
        mongoDown = true;
        t.service.cancelAuthorization(1);
        mongoDown = false;
        assertEquals(true, comand.get("paid"));

        assertEquals(1, reconciliation.reconcile(inOneMinute()));
        assertEquals(false, comand.get("paid"));
        assertEquals(0, reconciliation.reconcile(inOneMinute()));
    }

    @Test
    void prepaidOrderIsNotExpiredAndStartsExactlyOnce() throws Exception {
        for (boolean captured : List.of(true, false)) {
            setUp();
            payments.clear();
            comandIs(ComandStatus.AWAIT_PAYMENT);
            comand.set("createdAt", LocalDateTime.now().minusMinutes(20));
            payment(1, PaymentService.STATUS_PENDING);
            mongoDown = true;
            if (captured) captureConfirmed(1); else cardAuthorized(1);
            mongoDown = false;

            // MongoDB riparte dopo i 15 minuti concessi per pagare: il controllo delle scadenze passa per primo
            assertEquals(0, orders.expireUnpaid(LocalDateTime.now()));
            assertEquals("AWAIT_PAYMENT", comand.get("status"));
            verifyCanceled(1, 0);

            assertEquals(1, reconciliation.reconcile(inOneMinute()));
            assertEquals("AWAIT", comand.get("status"));
            assertPaidWith(1, !captured);
            assertEquals(0, reconciliation.reconcile(inOneMinute()));
            verify(t.publisher, times(1)).publishEvent(new ComandCreatedEvent("cmd_1", "7"));
        }
    }

    @Test
    void unpaidOrderStillExpires() {
        comandIs(ComandStatus.AWAIT_PAYMENT);
        comand.set("createdAt", LocalDateTime.now().minusMinutes(20));
        payment(1, PaymentService.STATUS_PENDING);

        assertEquals(1, orders.expireUnpaid(LocalDateTime.now()));
        assertEquals("DELETED", comand.get("status"));
    }

    @Test
    void aLongOutageIsRecoveredFromWhereItStarted() {
        comandIs(ComandStatus.PENDING);
        LocalDateTime start = LocalDateTime.now();
        assertEquals(0, reconciliation.reconcile(start)); // tutto controllato fin qui
        PaymentJpa p = payment(1, PaymentService.STATUS_COMPLETED);
        ReflectionTestUtils.setField(p, "updatedAt", start.plusMinutes(1));

        when(comand.mongo.find(any(org.springframework.data.mongodb.core.query.Query.class),
                eq(com.modules.ordermodule.model.ComandJpa.class), anyString()))
                .thenThrow(new DataAccessResourceFailureException("mongo down"))
                .thenThrow(new DataAccessResourceFailureException("mongo down"))
                .thenAnswer(i -> List.of(comand.read()));
        assertThrows(DataAccessResourceFailureException.class, () -> reconciliation.reconcile(start.plusMinutes(2)));
        assertThrows(DataAccessResourceFailureException.class, () -> reconciliation.reconcile(start.plusHours(3)));

        assertEquals(1, reconciliation.reconcile(start.plusHours(5)));
        assertPaidWith(1, false);
    }

    @Test
    void paymentStillBeingRecordedIsLeftToItsOwnNotification() {
        comandIs(ComandStatus.PENDING);
        payment(1, PaymentService.STATUS_COMPLETED);

        assertEquals(0, reconciliation.reconcile(LocalDateTime.now()));
        assertNull(comand.get("paid"));
    }
}
