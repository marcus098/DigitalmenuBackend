package com.modules.mainapp.payment.sumup;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Quanto è già stato restituito, letto dalla transazione SumUp (i rimborsi non vengono notificati). */
class SumUpGatewayTest {

    private static long refunded(String json) {
        return SumUpGateway.parseRefundedCents(new JsonMapper().readTree(json));
    }

    @Test
    void refundedAmountOfATransaction() {
        assertEquals(0, refunded("{\"amount\":15.0,\"status\":\"SUCCESSFUL\"}"));
        assertEquals(0, refunded("{\"amount\":15.0,\"events\":[{\"type\":\"PAYOUT\",\"amount\":14.7,\"status\":\"PAID_OUT\"},"
                + "{\"type\":\"REFUND\",\"amount\":15.0,\"status\":\"FAILED\"}]}"));
        assertEquals(1210, refunded("{\"amount\":15.0,\"events\":[{\"type\":\"REFUND\",\"amount\":4.1,\"status\":\"REFUNDED\"},"
                + "{\"type\":\"REFUND\",\"amount\":8,\"status\":\"PENDING\"}]}"));
        assertEquals(1500, refunded("{\"amount\":15.0,\"status\":\"REFUNDED\"}"));
        assertEquals(0, refunded("{}"));
    }
}
