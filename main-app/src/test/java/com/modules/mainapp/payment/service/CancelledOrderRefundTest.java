package com.modules.mainapp.payment.service;

import com.modules.common.model.Comand;
import com.modules.common.model.ComandCheckout;
import com.modules.common.model.ComandHistoryEntry;
import com.modules.common.model.enums.ComandStatus;
import com.modules.mainapp.payment.PaymentAuthorizationVoidedEvent;
import com.modules.mainapp.payment.PaymentAuthorizedEvent;
import com.modules.mainapp.payment.PaymentCompletedEvent;
import com.modules.mainapp.payment.PaymentRefundedEvent;
import com.modules.mainapp.payment.RefundRequestedEvent;
import com.modules.mainapp.payment.entity.PaymentJpa;
import com.modules.mainapp.payment.entity.PaymentProvider;
import com.modules.mainapp.payment.job.PaymentReconciliationJob;
import com.modules.mainapp.payment.listener.PaymentEventsListener;
import com.modules.mainapp.payment.stripe.StripeCredentials;
import com.modules.mainapp.payment.sumup.SumUpCredentials;
import com.modules.mainapp.payment.sumup.SumUpException;
import com.modules.ordermodule.event.ComandStatusChangedEvent;
import com.modules.ordermodule.kafka.OrderUpdateProducer;
import com.modules.ordermodule.repository.MongoComandLogRepository;
import com.modules.ordermodule.repository.MongoComandReadRepository;
import com.modules.ordermodule.service.ComandPaymentOperations;
import com.modules.ordermodule.service.ComandStatusUpdater;
import com.modules.ordermodule.service.FakeComandCollection;
import com.modules.ordermodule.service.OrderComandService;
import com.modules.ordermodule.utils.OrderUtilsImpl;
import com.modules.servletconfiguration.security.AuthenticatedUserProvider;
import com.stripe.exception.InvalidRequestException;
import com.stripe.exception.StripeException;
import com.stripe.model.PaymentIntent;
import com.stripe.model.Refund;
import com.stripe.param.RefundCreateParams;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.modules.mainapp.payment.service.PaymentService.*;
import static com.modules.mainapp.payment.service.PaymentTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Ordine annullato dopo l'incasso: il cliente riavrà i soldi una volta sola, e solo quando è giusto. Dal cambio di stato
 * al provider con servizi e listener veri; finti solo database, Stripe e SumUp.
 */
class CancelledOrderRefundTest {

    private final StripeCredentials stripeCreds = new StripeCredentials(7, "sk_test_x", "acct_own");
    private final SumUpCredentials sumupCreds = new SumUpCredentials(7, "sup_sk_x", "MC123");
    private PaymentTestSupport t;
    private List<PaymentJpa> payments;
    private FakeComandCollection comand;
    private CancellationRefunds refunds;
    private PaymentEventsListener listener;
    private PaymentReconciliationJob reconciliation;
    private OrderComandService orders;
    /** Il server si ferma subito dopo l'annullamento: gli eventi si perdono. */
    private boolean crashed;

    @BeforeEach
    void setUp() throws Exception {
        crashed = false;
        t = new PaymentTestSupport();
        payments = new FakePaymentsTable(t.repo).rows;
        when(t.accounts.stripeCredentials(7L)).thenReturn(Optional.of(stripeCreds));
        when(t.accounts.sumupCredentials(7L)).thenReturn(Optional.of(sumupCreds));
        when(t.stripe.createRefund(any(), any(), any())).thenAnswer(i -> refund("succeeded"));
        doAnswer(i -> { dispatch(i.getArgument(0)); return null; }).when(t.publisher).publishEvent(any(Object.class));
    }

    private static Refund refund(String status) {
        Refund r = new Refund();
        r.setId("re_1");
        r.setStatus(status);
        return r;
    }

    private void dispatch(Object e) {
        if (crashed) return;
        switch (e) {
            case ComandStatusChangedEvent s -> listener.onComandStatusChanged(s);
            case RefundRequestedEvent r -> refunds.onRequested(r);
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
        AuthenticatedUserProvider auth = mock(AuthenticatedUserProvider.class);
        when(auth.getAgencyId()).thenReturn(7L);
        ReflectionTestUtils.setField(t.service, "authUserProvider", auth);
        OrderUpdateProducer kafka = mock(OrderUpdateProducer.class);
        orders = new OrderComandService();
        ReflectionTestUtils.setField(orders, "mongoComandReadRepository", reads);
        ReflectionTestUtils.setField(orders, "mongoComandLogRepository", mock(MongoComandLogRepository.class));
        ReflectionTestUtils.setField(orders, "mongoTemplate", comand.mongo);
        ReflectionTestUtils.setField(orders, "statusUpdater", new ComandStatusUpdater(comand.mongo));
        ReflectionTestUtils.setField(orders, "eventPublisher", t.publisher);
        ReflectionTestUtils.setField(orders, "orderUpdateProducer", kafka);
        ReflectionTestUtils.setField(orders, "authUserProvider", auth);
        ReflectionTestUtils.setField(orders, "paymentOperations",
                new StaticListableBeanFactory(Map.of("payments", t.service)).getBeanProvider(ComandPaymentOperations.class));
        refunds = t.refunds(comand.mongo);
        listener = new PaymentEventsListener(comand.mongo, t.comands, kafka, t.service, orders, refunds);
        reconciliation = new PaymentReconciliationJob(t.repo, comand.mongo, listener);
    }

    private PaymentJpa stripeRow(int n, String status) {
        PaymentJpa p = stripePayment(status);
        p.setId(n);
        p.setStripePaymentIntentId("pi_" + n);
        ReflectionTestUtils.setField(p, "updatedAt", LocalDateTime.now());
        payments.add(p);
        return p;
    }

    private PaymentJpa sumupRow(String status, boolean upfront) {
        PaymentJpa p = sumupPayment(status, upfront);
        p.setCapturedUpfront(upfront);
        p.setSumupTransactionId("tx_1");
        ReflectionTestUtils.setField(p, "updatedAt", LocalDateTime.now());
        payments.add(p);
        return p;
    }

    private void paidWith(String ref) {
        comand.set("paid", true).set("paymentIntentId", ref).set("paymentAuthorized", false);
    }

    private int staffSets(ComandStatus to) {
        return orders.changeStatusToComand("cmd_1", to).join();
    }

    private void collected(int n) {
        t.service.processStripeEvent(7, event("payment_intent.succeeded",
                "{\"id\":\"pi_" + n + "\",\"object\":\"payment_intent\",\"amount\":1500}"));
    }

    private void verifyStripeRefunds(int times) throws Exception {
        verify(t.stripe, times(times)).createRefund(any(), any(), any());
    }

    private void verifySumUpRefunds(int times) throws Exception {
        verify(t.sumup, times(times)).refund(any(), any(), anyLong());
    }

    /** {refundRequested, refundFailed} sul pagamento e sulla comanda: devono dire la stessa cosa. */
    private void assertFlags(PaymentJpa p, boolean requested, boolean failed) {
        assertEquals(requested, p.isRefundRequested());
        assertEquals(failed, p.isRefundFailed());
        assertEquals(requested, comand.get("refundRequested"));
        assertEquals(failed, comand.get("refundFailed"));
    }

    private void assertRefunded(PaymentJpa p) {
        assertEquals(STATUS_REFUNDED, p.getStatus());
        assertEquals(1500L, p.getRefundedCents());
        assertEquals("DELETED", comand.get("status"));
        assertEquals(false, comand.get("paid"));
        assertEquals(true, comand.get("refunded"));
        assertFlags(p, false, false);
    }

    private void assertUntouched(PaymentJpa p) throws Exception {
        assertEquals(STATUS_COMPLETED, p.getStatus());
        assertFalse(p.isRefundRequested());
        assertNull(comand.get("refundRequested"));
        verifyStripeRefunds(0);
        verifySumUpRefunds(0);
        assertEquals(0, refunds.retryDue(LocalDateTime.now().plusDays(30)));
    }

    // ── Annullato dal personale ─────────────────────────────────────────────

    @Test
    void chiunqueAnnulliUnOrdineIncassato_ilClienteRiavraTutto() throws Exception {
        for (ComandStatus from : List.of(ComandStatus.AWAIT, ComandStatus.PENDING, ComandStatus.PROGRESS)) {
            for (boolean sumup : List.of(false, true)) {
                setUp();
                comandIs(from);
                PaymentJpa p = sumup ? sumupRow(STATUS_COMPLETED, false) : stripeRow(1, STATUS_COMPLETED);
                paidWith(p.externalRef());

                assertEquals(200, staffSets(ComandStatus.DELETED));

                assertRefunded(p);
                verifyStripeRefunds(sumup ? 0 : 1);
                verifySumUpRefunds(sumup ? 1 : 0);
                if (sumup) verify(t.sumup).refund(sumupCreds, "tx_1", 1500);
            }
        }
    }

    @Test
    void giaRimborsatoInParte_tornaSoloIlResto() throws Exception {
        comandIs(ComandStatus.PENDING);
        PaymentJpa p = stripeRow(1, STATUS_PARTIALLY_REFUNDED);
        p.setRefundedCents(500L);
        paidWith("pi_1");

        staffSets(ComandStatus.DELETED);

        ArgumentCaptor<RefundCreateParams> params = ArgumentCaptor.forClass(RefundCreateParams.class);
        verify(t.stripe).createRefund(eq(stripeCreds), params.capture(), any());
        assertEquals(1000L, params.getValue().getAmount());
        assertRefunded(p);
    }

    @Test
    void pagatoDueVolte_tornanoTuttiEDue() throws Exception {
        comandIs(ComandStatus.PROGRESS);
        PaymentJpa a = stripeRow(1, STATUS_COMPLETED), b = stripeRow(2, STATUS_COMPLETED);
        paidWith("pi_1");

        staffSets(ComandStatus.DELETED);

        verifyStripeRefunds(2);
        assertRefunded(a);
        assertRefunded(b);
    }

    @Test
    void richiesteENotificheRipetute_unSoloRimborso() throws Exception {
        comandIs(ComandStatus.PENDING);
        PaymentJpa p = stripeRow(1, STATUS_COMPLETED);
        paidWith("pi_1");

        staffSets(ComandStatus.DELETED);
        staffSets(ComandStatus.DELETED);
        collected(1);
        t.service.processStripeEvent(7, event("charge.refunded", "{\"id\":\"ch_1\",\"object\":\"charge\","
                + "\"payment_intent\":\"pi_1\",\"amount\":1500,\"amount_refunded\":1500,\"refunded\":true}"));
        reconciliation.reconcile(LocalDateTime.now().plusMinutes(1));
        refunds.retryDue(LocalDateTime.now().plusDays(1));

        verifyStripeRefunds(1);
        assertRefunded(p);
    }

    @Test
    void piuIstanzeNelloStessoMomento_unSoloTentativo() throws Exception {
        comandIs(ComandStatus.PENDING);
        PaymentJpa p = stripeRow(1, STATUS_COMPLETED);
        paidWith("pi_1");
        doThrow(refused("balance_insufficient")).doAnswer(i -> { Thread.sleep(150); return refund("succeeded"); })
                .when(t.stripe).createRefund(any(), any(), any());
        staffSets(ComandStatus.DELETED);

        LocalDateTime later = LocalDateTime.now().plusMinutes(2);
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 8; i++) pool.submit(() -> { go.await(); return refunds.retryDue(later); });
            go.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }

        verifyStripeRefunds(2); // il primo rifiutato, poi uno solo
        assertRefunded(p);
    }

    // ── Quando i soldi NON tornano da soli ──────────────────────────────────

    @Test
    void ordineCompletatoOChiusoInCassa_restaIlRimborsoAMano() throws Exception {
        Map<String, Object[]> served = Map.of(
                "completato", new Object[]{ComandStatus.COMPLETED, "note", ""},
                "conto chiuso", new Object[]{ComandStatus.PROGRESS, "checkout", new ComandCheckout()},
                "completato e poi riaperto", new Object[]{ComandStatus.PROGRESS, "history", List.of(
                        ComandHistoryEntry.status(ComandHistoryEntry.system(), ComandStatus.PROGRESS, ComandStatus.COMPLETED))});
        for (Map.Entry<String, Object[]> s : served.entrySet()) {
            setUp();
            comandIs((ComandStatus) s.getValue()[0]);
            comand.set((String) s.getValue()[1], s.getValue()[2]);
            PaymentJpa p = stripeRow(1, STATUS_COMPLETED);
            paidWith("pi_1");

            assertEquals(200, staffSets(ComandStatus.DELETED), s.getKey());
            reconciliation.reconcile(LocalDateTime.now().plusMinutes(1));

            assertUntouched(p);
            assertEquals(true, comand.get("paid"), s.getKey());
            t.service.refund(1, null); // a mano si può sempre
            verifyStripeRefunds(1);
        }
    }

    @Test
    void ordineAnnullatoPrimaDellaPubblicazione_nonSiTocca() throws Exception {
        comandIs(ComandStatus.DELETED);
        PaymentJpa p = stripeRow(1, STATUS_COMPLETED);
        paidWith("pi_1");

        staffSets(ComandStatus.DELETED);
        reconciliation.reconcile(LocalDateTime.now().plusMinutes(1)); // primo avvio: guarda indietro di 2 giorni
        assertUntouched(p);

        // e nemmeno il pagamento che la comanda non sapeva di avere
        comand.set("paid", null).set("paymentIntentId", null);
        reconciliation.reconcile(LocalDateTime.now().plusMinutes(1));
        assertEquals(true, comand.get("paid"));
        assertUntouched(p);
    }

    @Test
    void ordineRiaperto_ilRimborsoNonServePiu() throws Exception {
        comandIs(ComandStatus.PENDING);
        PaymentJpa p = stripeRow(1, STATUS_COMPLETED);
        paidWith("pi_1");
        doThrow(refused("balance_insufficient")).when(t.stripe).createRefund(any(), any(), any());
        staffSets(ComandStatus.DELETED);
        assertFlags(p, true, false);

        staffSets(ComandStatus.PROGRESS);
        refunds.retryDue(LocalDateTime.now().plusMinutes(2));

        verifyStripeRefunds(1);
        assertFlags(p, false, false);
        assertEquals(STATUS_COMPLETED, p.getStatus());
    }

    // ── Pagamento che arriva quando l'ordine è già annullato ────────────────

    @Test
    void pagamentoArrivatoDopoLAnnullamento_tornaIndietro() throws Exception {
        Map<String, Runnable> cancels = Map.of(
                "scaduto senza pagare", () -> {
                    comandIs(ComandStatus.AWAIT_PAYMENT);
                    comand.set("createdAt", LocalDateTime.now().minusMinutes(20));
                    assertEquals(1, orders.expireUnpaid(LocalDateTime.now()));
                },
                "tavolo chiuso", () -> {
                    comandIs(ComandStatus.AWAIT);
                    OrderUtilsImpl utils = new OrderUtilsImpl();
                    ReflectionTestUtils.setField(utils, "mongoTemplate", comand.mongo);
                    assertTrue(utils.cancelIfUnpaid("cmd_1", 7L, ComandStatus.AWAIT, null));
                },
                "annullato dal personale", () -> {
                    comandIs(ComandStatus.PENDING);
                    assertEquals(200, staffSets(ComandStatus.DELETED));
                });
        for (Map.Entry<String, Runnable> c : cancels.entrySet()) {
            setUp();
            c.getValue().run();
            PaymentJpa p = stripeRow(1, STATUS_PENDING);

            collected(1);
            collected(1);

            verifyStripeRefunds(1);
            assertRefunded(p);
        }
    }

    /** "In cucina" fa partire l'incasso della carta; l'ordine viene annullato prima della conferma di Stripe. */
    @Test
    void annullatoMentreStripeStaIncassando_tornaIndietro() throws Exception {
        comandIs(ComandStatus.PROGRESS);
        PaymentJpa p = stripeRow(1, STATUS_AUTHORIZED);
        comand.set("paid", true).set("paymentAuthorized", true).set("paymentIntentId", "pi_1");
        when(t.stripe.cancelPaymentIntent(any(), any())).thenThrow(refused("payment_intent_unexpected_state"));

        staffSets(ComandStatus.DELETED);
        verifyStripeRefunds(0);
        collected(1);

        verifyStripeRefunds(1);
        assertRefunded(p);
    }

    @Test
    void cartaSoloBloccata_siLiberaSenzaRimborso() throws Exception {
        comandIs(ComandStatus.PENDING);
        PaymentJpa p = stripeRow(1, STATUS_AUTHORIZED);
        comand.set("paid", true).set("paymentAuthorized", true).set("paymentIntentId", "pi_1");
        PaymentIntent canceled = new PaymentIntent();
        canceled.setStatus("canceled");
        when(t.stripe.cancelPaymentIntent(any(), any())).thenReturn(canceled);

        staffSets(ComandStatus.DELETED);

        assertEquals(STATUS_CANCELED, p.getStatus());
        verifyStripeRefunds(0);
        assertNull(comand.get("refundRequested"));
    }

    @Test
    void serverFermatoSubitoDopoLAnnullamento_ilRimborsoSiChiedeAlRiavvio() throws Exception {
        comandIs(ComandStatus.PENDING);
        PaymentJpa p = stripeRow(1, STATUS_COMPLETED);
        paidWith("pi_1");
        crashed = true;
        staffSets(ComandStatus.DELETED);
        crashed = false;
        verifyStripeRefunds(0);

        assertEquals(1, reconciliation.reconcile(LocalDateTime.now().plusMinutes(1)));

        verifyStripeRefunds(1);
        assertRefunded(p);
    }

    // ── Il provider rifiuta ─────────────────────────────────────────────────

    private static StripeException refused(String code) {
        return new InvalidRequestException("rifiutato: " + code, null, "req_1", code, 400, null);
    }

    @Test
    void rifiutato_restaAnnullatoESiRiprovaSempreMenoSpesso() throws Exception {
        comandIs(ComandStatus.PENDING);
        PaymentJpa p = stripeRow(1, STATUS_COMPLETED);
        paidWith("pi_1");
        doThrow(refused("balance_insufficient")).when(t.stripe).createRefund(any(), any(), any());

        staffSets(ComandStatus.DELETED);

        assertEquals("DELETED", comand.get("status"));
        assertEquals(STATUS_COMPLETED, p.getStatus());
        assertFlags(p, true, false);
        LocalDateTime now = LocalDateTime.now();
        Duration previous = Duration.ZERO;
        for (int attempt = 2; attempt < CancellationRefunds.MAX_ATTEMPTS; attempt++) {
            LocalDateTime due = p.getRefundNextAttemptAt();
            Duration wait = Duration.between(now, due);
            assertTrue(wait.compareTo(previous.minusSeconds(5)) >= 0, "le attese crescono: " + previous + " poi " + wait);
            assertEquals(0, refunds.retryDue(due.minusSeconds(10)), "prima del momento non si riprova");
            assertEquals(1, refunds.retryDue(due));
            verifyStripeRefunds(attempt);
            previous = wait;
            now = due;
        }
        // Una chiave per tentativo: con la stessa Stripe ripeterebbe il primo rifiuto
        ArgumentCaptor<String> keys = ArgumentCaptor.forClass(String.class);
        verify(t.stripe, atLeastOnce()).createRefund(any(), any(), keys.capture());
        assertEquals(keys.getAllValues().size(), keys.getAllValues().stream().distinct().count());

        // Il saldo è tornato: al tentativo dopo riesce
        doAnswer(i -> refund("succeeded")).when(t.stripe).createRefund(any(), any(), any());
        assertEquals(1, refunds.retryDue(p.getRefundNextAttemptAt()));
        assertRefunded(p);
    }

    @Test
    void tentativiFiniti_ciSiFermaERestaIlRimborsoAMano() throws Exception {
        comandIs(ComandStatus.PENDING);
        PaymentJpa p = stripeRow(1, STATUS_COMPLETED);
        paidWith("pi_1");
        when(t.accounts.stripeCredentials(7L)).thenReturn(Optional.empty()); // Stripe scollegato
        staffSets(ComandStatus.DELETED);
        for (int i = 1; i < CancellationRefunds.MAX_ATTEMPTS; i++) refunds.retryDue(LocalDateTime.now().plusDays(10L * i));

        assertFlags(p, true, true);
        assertEquals(StripePaymentProvider.WRONG_ACCOUNT, p.getRefundError());
        assertEquals(0, refunds.retryDue(LocalDateTime.now().plusYears(1)));

        when(t.accounts.stripeCredentials(7L)).thenReturn(Optional.of(stripeCreds));
        t.service.refund(1, null);
        t.service.processStripeEvent(7, event("charge.refunded", "{\"id\":\"ch_1\",\"object\":\"charge\","
                + "\"payment_intent\":\"pi_1\",\"amount\":1500,\"amount_refunded\":1500,\"refunded\":true}"));
        assertRefunded(p);
    }

    @Test
    void stripeDiceCheEraGiaRimborsato_valeComeRiuscito() throws Exception {
        comandIs(ComandStatus.PENDING);
        PaymentJpa p = stripeRow(1, STATUS_COMPLETED);
        paidWith("pi_1");
        doThrow(refused("charge_already_refunded")).when(t.stripe).createRefund(any(), any(), any());

        staffSets(ComandStatus.DELETED);

        assertRefunded(p);
    }

    // ── SumUp ───────────────────────────────────────────────────────────────

    @Test
    void sumUpSuRichiestaRifiutato_seIlSaldoNonBastaSiRiprovaComePerGliAltri() throws Exception {
        comandIs(ComandStatus.AWAIT_APPROVAL);
        PaymentJpa p = sumupRow(STATUS_AUTHORIZED, true);
        comand.set("paymentAuthorized", true).set("paymentIntentId", "co_1");
        doThrow(new SumUpException(409, "saldo insufficiente")).when(t.sumup).refund(any(), any(), anyLong());

        assertEquals(200, staffSets(ComandStatus.DELETED));
        assertFlags(p, true, false);
        verifySumUpRefunds(1);
        t.service.settleStaleAuthorizations(LocalDateTime.now().plusDays(1)); // il vecchio controllo non lo tocca più
        verifySumUpRefunds(1);

        doNothing().when(t.sumup).refund(any(), any(), anyLong());
        refunds.retryDue(LocalDateTime.now().plusMinutes(2));
        verifySumUpRefunds(2);
        assertRefunded(p);
    }

    @Test
    void sumUpSuRichiestaRifiutato_tentativiFiniti_siPuoRimborsareAMano() throws Exception {
        comandIs(ComandStatus.AWAIT_APPROVAL);
        PaymentJpa p = sumupRow(STATUS_AUTHORIZED, true);
        comand.set("paymentAuthorized", true).set("paymentIntentId", "co_1");
        doThrow(new SumUpException(409, "saldo insufficiente")).when(t.sumup).refund(any(), any(), anyLong());
        staffSets(ComandStatus.DELETED);
        for (int i = 1; i < CancellationRefunds.MAX_ATTEMPTS; i++) refunds.retryDue(LocalDateTime.now().plusDays(10L * i));
        assertFlags(p, true, true);

        doNothing().when(t.sumup).refund(any(), any(), anyLong());
        t.service.refund(9, null);
        assertRefunded(p);
    }

    /** Risposta persa ma rimborso fatto: SumUp rifiuta il secondo, e la transazione dice che i soldi sono già tornati. */
    @Test
    void sumUpSenzaRisposta_nonSiRimborsaDueVolte() throws Exception {
        comandIs(ComandStatus.PENDING);
        PaymentJpa p = sumupRow(STATUS_COMPLETED, false);
        paidWith("co_1");
        doThrow(new SumUpException("timeout", null)).doThrow(new SumUpException(409, "not refundable"))
                .when(t.sumup).refund(any(), any(), anyLong());
        when(t.sumup.refundedCents(sumupCreds, "tx_1")).thenReturn(1500L);

        staffSets(ComandStatus.DELETED);
        assertFlags(p, true, false);
        verify(t.sumup, never()).refundedCents(any(), any());

        refunds.retryDue(LocalDateTime.now().plusMinutes(2));
        assertRefunded(p);
    }

    @Test
    void sumUpGiaRimborsatoInParteDallaDashboardSumUp_tornaSoloIlResto() throws Exception {
        comandIs(ComandStatus.PENDING);
        PaymentJpa p = sumupRow(STATUS_COMPLETED, false);
        paidWith("co_1");
        doThrow(new SumUpException(422, "INVALID_AMOUNT")).when(t.sumup).refund(sumupCreds, "tx_1", 1500);
        when(t.sumup.refundedCents(sumupCreds, "tx_1")).thenReturn(400L);

        staffSets(ComandStatus.DELETED);
        assertEquals(400L, p.getRefundedCents());
        assertFlags(p, true, false);

        refunds.retryDue(LocalDateTime.now().plusMinutes(2));
        verify(t.sumup).refund(sumupCreds, "tx_1", 1100);
        assertRefunded(p);
    }

    // ── Quello che leggono sito e app ───────────────────────────────────────

    @Test
    void ilJsonDiceSoloSeIlRimborsoEInAttesaONonRiuscito() {
        PaymentJpa p = stripePayment(STATUS_COMPLETED);
        assertJson(p, false, false);
        p.setRefundRequestedAt(LocalDateTime.now());
        p.setRefundError("saldo insufficiente");
        assertJson(p, true, false);
        p.setRefundFailedAt(LocalDateTime.now());
        assertJson(p, true, true);
        p.setStatus(STATUS_REFUNDED);
        assertJson(p, false, false);

        Comand c = new com.modules.ordermodule.model.ComandJpa();
        c.setRefundOnCancel(true);
        c.setRefundRequested(true);
        JsonNode json = new JsonMapper().valueToTree(c);
        assertTrue(json.get("refundRequested").asBoolean());
        assertFalse(json.has("refundOnCancel"), "segno interno");
    }

    private static void assertJson(PaymentJpa p, boolean requested, boolean failed) {
        JsonNode json = new JsonMapper().valueToTree(p);
        assertEquals(requested, json.get("refundRequested").asBoolean());
        assertEquals(failed, json.get("refundFailed").asBoolean());
        for (String internal : List.of("refundRequestedAt", "refundAttempts", "refundNextAttemptAt", "refundFailedAt", "refundError")) {
            assertFalse(json.has(internal), internal);
        }
    }
}
