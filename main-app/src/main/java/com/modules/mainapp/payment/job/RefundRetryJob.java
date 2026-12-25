package com.modules.mainapp.payment.job;

import com.modules.common.logs.errorlog.ErrorLog;
import com.modules.mainapp.payment.service.CancellationRefunds;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/** Ogni minuto: riprova i rimborsi degli ordini annullati non ancora riusciti (vedi {@link CancellationRefunds}). */
@Component
public class RefundRetryJob {

    private final CancellationRefunds refunds;

    public RefundRetryJob(CancellationRefunds refunds) {
        this.refunds = refunds;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 75_000)
    public void run() {
        try {
            refunds.retryDue(LocalDateTime.now());
        } catch (Exception e) {
            ErrorLog.logger.error("Errore job rimborsi", e);
        }
    }
}
