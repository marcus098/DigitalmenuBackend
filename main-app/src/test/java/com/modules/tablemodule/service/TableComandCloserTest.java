package com.modules.tablemodule.service;

import com.modules.common.finders.OrderUtils;
import com.modules.common.model.Comand;
import com.modules.common.model.ComandHistoryEntry;
import com.modules.common.model.enums.ComandHistoryAction;
import com.modules.common.model.enums.ComandStatus;
import com.modules.ordermodule.event.ComandStatusChangedEvent;
import com.modules.ordermodule.exception.OrderRejectedException;
import com.modules.ordermodule.model.ComandJpa;
import com.modules.ordermodule.service.ComandPaymentOperations;
import com.modules.ordermodule.service.FakeComandCollection;
import com.modules.ordermodule.utils.OrderUtilsImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Chiusura del tavolo: ordini QR mai accettati → DELETED (con evento per i pagamenti), accettati → COMPLETED. */
class TableComandCloserTest {

    private OrderUtils orderUtils;
    private ApplicationEventPublisher events;
    private ComandPaymentOperations payments;
    private TableComandCloser closer;

    @BeforeEach
    void setUp() {
        orderUtils = mock(OrderUtils.class);
        events = mock(ApplicationEventPublisher.class);
        closer = new TableComandCloser();
        ReflectionTestUtils.setField(closer, "orderUtils", orderUtils);
        ReflectionTestUtils.setField(closer, "eventPublisher", events);
        payments = mock(ComandPaymentOperations.class);
        ReflectionTestUtils.setField(closer, "paymentOperations",
                new StaticListableBeanFactory(Map.of("payments", payments)).getBeanProvider(ComandPaymentOperations.class));
        when(orderUtils.updateStatusIfIn(anyList(), anyLong(), anyList(), any(), any())).thenReturn(1L);
        when(orderUtils.cancelIfUnpaid(any(), anyLong(), any(), any())).thenReturn(true);
    }

    private void waiting(Comand... comands) {
        when(orderUtils.findByTableSessionIdAndIdAgencyAndStatusIn(eq("sess-1"), eq(7L), anyList())).thenReturn(List.of(comands));
    }

    private static Comand paid(String id, ComandStatus status) {
        Comand c = comand(id, status);
        c.setPaid(true);
        c.setCreatedAt(LocalDateTime.of(2026, 12, 24, 20, 41));
        return c;
    }

    private static Comand comand(String id, ComandStatus status) {
        ComandJpa c = new ComandJpa();
        c.setId(id);
        c.setStatus(status);
        return c;
    }

    @Test
    void ordiniMaiAccettatiAnnullati_accettatiCompletati() {
        when(orderUtils.findByTableSessionIdAndIdAgencyAndStatusIn(eq("sess-1"), eq(7L), anyList())).thenReturn(List.of(
                comand("qr", ComandStatus.AWAIT),
                comand("prepay", ComandStatus.AWAIT_PAYMENT),
                comand("accettata", ComandStatus.PENDING),
                comand("cucina", ComandStatus.PROGRESS)));

        TableComandCloser.Result r = closer.closeSessionComands("sess-1", 7L, 1L, "test");

        assertEquals(2, r.cancelled());
        assertEquals(2, r.completed());
        verify(orderUtils).cancelIfUnpaid(eq("qr"), eq(7L), eq(ComandStatus.AWAIT), any());
        verify(orderUtils).cancelIfUnpaid(eq("prepay"), eq(7L), eq(ComandStatus.AWAIT_PAYMENT), any());
        verify(orderUtils).updateStatusIfIn(eq(List.of("accettata")), eq(7L), eq(List.of(ComandStatus.PENDING)), eq(ComandStatus.COMPLETED), any());
        verify(orderUtils).updateStatusIfIn(eq(List.of("cucina")), eq(7L), eq(List.of(ComandStatus.PROGRESS)), eq(ComandStatus.COMPLETED), any());

        // l'evento (annullamento autorizzazioni di pagamento) solo per le comande annullate
        ArgumentCaptor<Object> ev = ArgumentCaptor.forClass(Object.class);
        verify(events, times(2)).publishEvent(ev.capture());
        List<String> ids = ev.getAllValues().stream().map(e -> ((ComandStatusChangedEvent) e).comandId()).toList();
        assertEquals(List.of("qr", "prepay"), ids);
        ev.getAllValues().forEach(e -> assertEquals(ComandStatus.DELETED, ((ComandStatusChangedEvent) e).newStatus()));
        verify(orderUtils).saveAllLogs(argThat(l -> l.size() == 4));
    }

    @Test
    void storicoNelloStessoUpdate_daStatoAStato_conChiChiude() {
        when(orderUtils.findByTableSessionIdAndIdAgencyAndStatusIn(any(), anyLong(), anyList()))
                .thenReturn(List.of(comand("cucina", ComandStatus.PROGRESS)));

        closer.closeSessionComands("sess-1", 7L, 5L, "test");

        ArgumentCaptor<ComandHistoryEntry> entry = ArgumentCaptor.forClass(ComandHistoryEntry.class);
        verify(orderUtils).updateStatusIfIn(eq(List.of("cucina")), eq(7L), anyList(), eq(ComandStatus.COMPLETED), entry.capture());
        assertEquals(ComandHistoryAction.STATUS, entry.getValue().getAction());
        assertEquals(ComandStatus.PROGRESS, entry.getValue().getFrom());
        assertEquals(ComandStatus.COMPLETED, entry.getValue().getTo());
        assertEquals(5L, entry.getValue().getBy().getId());
        assertNotNull(entry.getValue().getAt());
    }

    @Test
    void cercaAncheGliOrdiniInAttesaDiPagamento() {
        when(orderUtils.findByTableSessionIdAndIdAgencyAndStatusIn(any(), anyLong(), anyList())).thenReturn(List.of());
        closer.closeSessionComands("sess-1", 7L, 1L, "test");
        verify(orderUtils).findByTableSessionIdAndIdAgencyAndStatusIn(eq("sess-1"), eq(7L),
                argThat(l -> l.containsAll(List.of("AWAIT", "AWAIT_PAYMENT", "PENDING", "PROGRESS"))));
    }

    @Test
    void transizioneConcorrente_nessunEventoNeLog() {
        // il cameriere ha accettato l'ordine un attimo prima: l'update condizionale su AWAIT non trova nulla
        when(orderUtils.findByTableSessionIdAndIdAgencyAndStatusIn(any(), anyLong(), anyList()))
                .thenReturn(List.of(comand("qr", ComandStatus.AWAIT)));
        when(orderUtils.cancelIfUnpaid(any(), anyLong(), any(), any())).thenReturn(false);

        TableComandCloser.Result r = closer.closeSessionComands("sess-1", 7L, 1L, "test");

        assertFalse(r.any());
        verifyNoInteractions(events);
        verify(orderUtils, never()).saveAllLogs(anyList());
    }

    // ── ordini già pagati online ─────────────────────────────────────────────

    @Test
    void ordinePagatoMaiAccettato_nonSiAnnullaMai() {
        Comand authorized = comand("carta-bloccata", ComandStatus.AWAIT);
        authorized.setPaymentAuthorized(true);
        // pagato, ma la comanda non lo mostra ancora (MongoDB era fermo all'arrivo della notifica)
        when(payments.isPaidOrAuthorized("non-ancora-segnato")).thenReturn(true);
        waiting(paid("pagato", ComandStatus.AWAIT), authorized, comand("non-ancora-segnato", ComandStatus.AWAIT_PAYMENT),
                comand("da-pagare", ComandStatus.AWAIT));

        TableComandCloser.Result r = closer.closeSessionComands("sess-1", 7L, 1L, "test");

        assertEquals(1, r.cancelled(), "solo l'ordine mai pagato");
        verify(orderUtils).cancelIfUnpaid(eq("da-pagare"), eq(7L), eq(ComandStatus.AWAIT), any());
        verify(orderUtils, never()).updateStatusIfIn(anyList(), anyLong(), anyList(), eq(ComandStatus.DELETED), any());
        verify(orderUtils, times(1)).cancelIfUnpaid(any(), anyLong(), any(), any());
        verify(events, times(1)).publishEvent(any(ComandStatusChangedEvent.class));
    }

    @Test
    void ordinePagatoEAccettato_siCompletaComePrima() {
        waiting(paid("in-cucina", ComandStatus.PROGRESS));

        assertEquals(1, closer.closeSessionComands("sess-1", 7L, 1L, "test").completed());
    }

    @Test
    void pagamentoArrivatoDuranteLaChiusura_vinceSullAnnullamento() {
        FakeComandCollection db = new FakeComandCollection("cmd_1", 7L, ComandStatus.AWAIT);
        OrderUtilsImpl real = new OrderUtilsImpl();
        ReflectionTestUtils.setField(real, "mongoTemplate", db.mongo);

        db.set("paid", true);
        assertFalse(real.cancelIfUnpaid("cmd_1", 7L, ComandStatus.AWAIT, null));
        db.set("paid", null).set("paymentAuthorized", true);
        assertFalse(real.cancelIfUnpaid("cmd_1", 7L, ComandStatus.AWAIT, null));
        db.set("paymentAuthorized", false);
        assertFalse(real.cancelIfUnpaid("cmd_1", 8L, ComandStatus.AWAIT, null), "di un altro locale");
        assertEquals("AWAIT", db.get("status"));
        assertTrue(real.cancelIfUnpaid("cmd_1", 7L, ComandStatus.AWAIT, null));
        assertEquals("DELETED", db.get("status"));
    }

    @Test
    void primaDiChiudere_diceQualiOrdiniPagatiVannoAccettatiORifiutati() {
        waiting(paid("a", ComandStatus.AWAIT), comand("b", ComandStatus.AWAIT));

        OrderRejectedException e = assertThrows(OrderRejectedException.class,
                () -> closer.requireNoPaidToDecide(7L, "sess-1", null, "sess-1"));

        assertEquals(409, e.getStatus());
        assertEquals(TableComandCloser.PAID_ORDERS_TO_DECIDE, e.getCode());
        assertTrue(e.getMessage().contains("un ordine") && e.getMessage().contains("ore 20:41"), e.getMessage());
    }

    @Test
    void soloOrdiniDaPagare_siPuoChiudere() {
        waiting(comand("b", ComandStatus.AWAIT));
        assertDoesNotThrow(() -> closer.requireNoPaidToDecide(7L, "sess-1", ""));
        assertDoesNotThrow(() -> closer.requireNoPaidToDecide(7L, null, ""));
    }

    @Test
    void senzaSessione_nessunaQuery() {
        assertFalse(closer.closeSessionComands("", 7L, 1L, "test").any());
        assertFalse(closer.closeSessionComands(null, 7L, 1L, "test").any());
        verifyNoInteractions(orderUtils, events);
    }
}
