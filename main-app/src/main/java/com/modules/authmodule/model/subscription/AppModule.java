package com.modules.authmodule.model.subscription;

/** Moduli vendibili: ogni endpoint non di base appartiene a uno di questi. */
public enum AppModule {
    /** Tavoli, ordini al tavolo, cassa, camerieri, stampanti, app di sala. */
    SALA,
    /** Pagamenti online, prenotazioni, asporto e domicilio. */
    ONLINE,
    /** Tessere fedeltà. */
    LOYALTY,
    /** Riepiloghi, consigli e testi scritti dall'AI. */
    AI
}
