package com.modules.ordermodule.service;

import com.modules.cardmodule.service.CardService;
import com.modules.common.model.ComandCheckout;
import com.modules.common.model.enums.ComandStatus;
import com.modules.ordermodule.model.ComandJpa;
import com.modules.ordermodule.repository.MongoComandReadRepository;
import com.modules.ordermodule.request.CheckoutRequest;
import com.modules.servletconfiguration.security.AuthenticatedUserProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Cassa e "Paga online" facoltativo: un conto pagato con la carta non si incassa una seconda volta. */
class CheckoutPaidOnlineTest {

    private final FakeComandCollection comand = new FakeComandCollection("cmd_1", 7L, ComandStatus.COMPLETED);
    private final MongoComandReadRepository reads = mock(MongoComandReadRepository.class);
    private final ComandPaymentOperations payments = mock(ComandPaymentOperations.class);
    private CheckoutService service;

    @BeforeEach
    void setUp() {
        AuthenticatedUserProvider auth = mock(AuthenticatedUserProvider.class);
        when(auth.getAgencyId()).thenReturn(7L);
        when(auth.getUserId()).thenReturn(3L);
        when(reads.findById("cmd_1")).thenAnswer(i -> Optional.of(comand.read()));
        service = new CheckoutService(reads, mock(OrderComandService.class), mock(CardService.class), comand.mongo, auth,
                new StaticListableBeanFactory(Map.of("payments", payments)).getBeanProvider(ComandPaymentOperations.class));
    }

    private static CheckoutRequest cash() {
        return new CheckoutRequest(1500, 1500, "PCT", 0.0, 0, null, 0, false, false);
    }

    private void paidByAuthorization() {
        comand.set("paid", true).set("paymentAuthorized", true).set("paymentIntentId", "pi_1");
    }

    @Test
    void servedOrderPaidByAuthorizationIsNotToBeCollected() {
        assertEquals(1, service.toCheckout().size());
        paidByAuthorization();
        assertTrue(service.toCheckout().isEmpty());
    }

    @Test
    void billPaidOnlineWhileBeingClosedIsNotRecordedAsCash() {
        ComandJpa beforePayment = comand.read();
        when(reads.findById("cmd_1")).thenReturn(Optional.of(beforePayment)).thenAnswer(i -> Optional.of(comand.read()));
        paidByAuthorization(); // il webhook arriva tra la lettura della comanda e la chiusura

        ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> service.checkout("cmd_1", cash()));

        assertEquals(409, e.getStatusCode().value());
        assertEquals(CheckoutService.JUST_PAID_ONLINE, e.getReason());
        assertNull(comand.get("checkout"));
    }

    @Test
    void closingAPaidBillStaysPossibleAndIsMarkedPaidOnline() {
        paidByAuthorization();
        assertTrue(service.checkout("cmd_1", cash()).checkout().isPaidOnline());
        verifyNoInteractions(payments); // il pagamento valido non si tocca
    }

    @Test
    void closingTheBillVoidsThePaymentTheCustomerLeftHalfway() {
        when(payments.cancelUnfinishedIntents("cmd_1")).thenAnswer(i -> {
            assertNull(comand.get("checkout"), "prima si ferma il pagamento, poi si registra l'incasso");
            return true;
        });

        assertFalse(service.checkout("cmd_1", cash()).checkout().isPaidOnline());
        verify(payments).cancelUnfinishedIntents("cmd_1");
    }

    @Test
    void customerWhoJustPaidIsNotAskedForCash() {
        // SumUp risponde "già pagato": il pagamento viene registrato sulla comanda durante l'annullamento
        when(payments.cancelUnfinishedIntents("cmd_1")).thenAnswer(i -> { comand.set("paid", true); return false; });

        ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> service.checkout("cmd_1", cash()));

        assertEquals(CheckoutService.JUST_PAID_ONLINE, e.getReason());
        assertNull(comand.get("checkout"));
    }

    @Test
    void providerNotAnsweringDoesNotBlockTheTill() {
        when(payments.cancelUnfinishedIntents("cmd_1")).thenReturn(false);
        assertNotNull(service.checkout("cmd_1", cash()).checkout());
        assertNotNull(comand.get("checkout"));
    }

    @Test
    void alreadyClosedBillKeepsItsMessage() {
        List<ComandJpa> open = List.of(comand.read());
        when(reads.findById("cmd_1")).thenReturn(Optional.of(open.get(0))).thenAnswer(i -> Optional.of(comand.read()));
        comand.set("checkout", new ComandCheckout());

        ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> service.checkout("cmd_1", cash()));
        assertEquals("Conto già chiuso", e.getReason());
    }
}
