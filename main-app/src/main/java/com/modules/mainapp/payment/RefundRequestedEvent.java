package com.modules.mainapp.payment;

/** Rimborso chiesto dall'annullamento di una comanda già pagata: il primo tentativo parte subito. */
public record RefundRequestedEvent(String comandId) {
}
