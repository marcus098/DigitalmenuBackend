package com.modules.mainapp.controller;

import com.modules.ordermodule.exception.OrderRejectedException;
import com.modules.ordermodule.service.TableSessionService;
import com.modules.servletconfiguration.security.AuthenticatedUserProvider;
import com.modules.tablemodule.service.TableComandCloser;
import com.modules.tablemodule.service.TableService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

/** Chiudere o eliminare un tavolo con ordini già pagati online e mai accettati: 409 con il messaggio, niente cambia. */
class TableControllerCloseTest {

    private final TableService tables = mock(TableService.class);
    private final TableSessionService sessions = mock(TableSessionService.class);
    private final TableController controller = new TableController();

    @BeforeEach
    void setUp() {
        AuthenticatedUserProvider auth = mock(AuthenticatedUserProvider.class);
        when(auth.getAgencyId()).thenReturn(7L);
        ReflectionTestUtils.setField(controller, "tableService", tables);
        ReflectionTestUtils.setField(controller, "tableSessionService", sessions);
        ReflectionTestUtils.setField(controller, "authUserProvider", auth);
    }

    private void blocked() {
        doThrow(new OrderRejectedException(409, TableComandCloser.PAID_ORDERS_TO_DECIDE, "ordine delle 20:41"))
                .when(sessions).requireNoPaidToDecide(12L, 7L);
    }

    private static void assertBlocked(ResponseEntity<?> r) {
        assertEquals(409, r.getStatusCode().value());
        assertEquals(Map.of("message", "ordine delle 20:41", "code", "PAID_ORDERS_TO_DECIDE"), r.getBody());
    }

    @Test
    void chiudiComunque_siFerma() {
        blocked();
        assertBlocked(controller.freeAndCloseTable(12L));
        verifyNoInteractions(tables);
        verify(sessions, never()).closeSessionById(any(), anyLong());
    }

    @Test
    void chiudiEdElimina_siFerma() {
        blocked();
        assertBlocked(controller.deleteAndCloseTable(12L));
        verifyNoInteractions(tables);
    }

    @Test
    void senzaOrdiniPagati_chiudeComePrima() {
        when(tables.setBusyAndCloseComands(12L, false, 1)).thenReturn("");
        when(sessions.currentSessionId(12L, 7L)).thenReturn("sess-1");

        assertEquals(200, controller.freeAndCloseTable(12L).getStatusCode().value());
        verify(sessions).closeSessionById("sess-1", 7L);
    }
}
