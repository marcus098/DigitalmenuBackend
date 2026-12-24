package com.modules.mainapp.payment;

/**
 * Pubblicato a ogni rimborso. full = rimborso dell'intero importo (la comanda non risulta più pagata, se era pagata
 * proprio con questo pagamento). paymentRef = riferimento del provider, come {@code paymentIntentId} della comanda.
 */
public record PaymentRefundedEvent(String comandId, String idAgency, long refundedCents, boolean full, String paymentRef) {
}
