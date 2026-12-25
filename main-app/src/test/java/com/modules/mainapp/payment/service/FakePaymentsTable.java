package com.modules.mainapp.payment.service;

import com.modules.mainapp.payment.entity.PaymentJpa;
import com.modules.mainapp.payment.repository.PaymentRepository;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Predicate;

import static com.modules.mainapp.payment.service.PaymentService.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

/**
 * Tabella payments in memoria per la comanda "cmd_1": gli UPDATE condizionali cambiano una riga solo se la condizione è
 * vera in quel momento, uno alla volta come nel database.
 */
class FakePaymentsTable {

    final List<PaymentJpa> rows = new ArrayList<>();

    FakePaymentsTable(PaymentRepository repo) {
        when(repo.findByStripePaymentIntentId(any())).thenAnswer(i -> rows.stream()
                .filter(p -> i.getArgument(0).equals(p.getStripePaymentIntentId())).findFirst());
        when(repo.findBySumupCheckoutId(any())).thenAnswer(i -> rows.stream()
                .filter(p -> i.getArgument(0).equals(p.getSumupCheckoutId())).findFirst());
        when(repo.findByIdAndIdAgency(anyLong(), eq(7L))).thenAnswer(i -> rows.stream()
                .filter(p -> p.getId() == (Long) i.getArgument(0)).findFirst());
        when(repo.findByComandIdAndStatusInOrderByCreatedAtDesc(eq("cmd_1"), anyCollection())).thenAnswer(i ->
                rows.reversed().stream().filter(p -> ((Collection<?>) i.getArgument(1)).contains(p.getStatus())).toList());
        when(repo.existsByComandIdAndStatus(eq("cmd_1"), any())).thenAnswer(i ->
                rows.stream().anyMatch(p -> p.getStatus().equals(i.getArgument(1))));
        when(repo.findTop200ByStatusAndUpdatedAtLessThanEqualOrderByUpdatedAtAsc(any(), any())).thenAnswer(i ->
                rows.stream().filter(p -> p.getStatus().equals(i.getArgument(0))).toList());
        when(repo.findByStatusInAndUpdatedAtBetweenOrderByUpdatedAtAsc(anyCollection(), any(), any())).thenAnswer(i ->
                rows.stream().filter(p -> ((Collection<?>) i.getArgument(0)).contains(p.getStatus())
                        && !p.getUpdatedAt().isBefore(i.getArgument(1)) && !p.getUpdatedAt().isAfter(i.getArgument(2))).toList());
        when(repo.updateStatusIfIn(anyLong(), anyCollection(), any(), any())).thenAnswer(i ->
                update(i.getArgument(0), p -> ((Collection<?>) i.getArgument(1)).contains(p.getStatus()), p -> p.setStatus(i.getArgument(2))));
        when(repo.authorizeIfIn(anyLong(), anyCollection(), any(), anyBoolean(), any())).thenAnswer(i ->
                update(i.getArgument(0), p -> ((Collection<?>) i.getArgument(1)).contains(p.getStatus()), p -> {
                    p.setStatus(i.getArgument(2));
                    p.setCapturedUpfront(i.getArgument(3));
                }));
        when(repo.setRefunded(anyLong(), anyLong(), any(), any())).thenAnswer(i -> {
            long total = i.getArgument(1);
            return update(i.getArgument(0), p -> p.getRefundedCents() == null || p.getRefundedCents() <= total, p -> {
                p.setRefundedCents(total);
                p.setStatus(i.getArgument(2));
            });
        });
        when(repo.requestRefund(eq("cmd_1"), any())).thenAnswer(i -> rows.stream().mapToInt(r -> update(r.getId(),
                p -> p.getRefundRequestedAt() == null && (List.of(STATUS_COMPLETED, STATUS_PARTIALLY_REFUNDED).contains(p.getStatus())
                        || (STATUS_AUTHORIZED.equals(p.getStatus()) && Boolean.TRUE.equals(p.getCapturedUpfront()))), p -> {
                    p.setRefundRequestedAt(i.getArgument(1));
                    p.setRefundNextAttemptAt(i.getArgument(1));
                    p.setRefundAttempts(0);
                })).sum());
        when(repo.findTop100ByRefundNextAttemptAtLessThanEqualAndRefundFailedAtIsNullAndStatusInOrderByRefundNextAttemptAtAsc(any(), anyCollection()))
                .thenAnswer(i -> rows.stream().filter(p -> p.getRefundNextAttemptAt() != null
                        && !p.getRefundNextAttemptAt().isAfter(i.getArgument(0)) && p.getRefundFailedAt() == null
                        && ((Collection<?>) i.getArgument(1)).contains(p.getStatus())).toList());
        when(repo.claimRefundAttempt(anyLong(), anyInt(), any(), any())).thenAnswer(i -> {
            int attempts = i.getArgument(1);
            return update(i.getArgument(0), p -> p.getRefundAttempts() == attempts && p.isRefundRequested() && !p.isRefundFailed()
                    && !p.getRefundNextAttemptAt().isAfter(i.getArgument(2)), p -> {
                p.setRefundAttempts(attempts + 1);
                p.setRefundNextAttemptAt(i.getArgument(3));
            });
        });
        when(repo.setRefundError(anyLong(), any(), any())).thenAnswer(i -> update(i.getArgument(0),
                p -> !STATUS_REFUNDED.equals(p.getStatus()), p -> {
                    p.setRefundError(i.getArgument(1));
                    p.setRefundFailedAt(i.getArgument(2));
                }));
        when(repo.dropRefundRequest(anyLong())).thenAnswer(i -> update(i.getArgument(0),
                p -> !STATUS_REFUNDED.equals(p.getStatus()), p -> {
                    p.setRefundRequestedAt(null);
                    p.setRefundNextAttemptAt(null);
                    p.setRefundFailedAt(null);
                }));
    }

    PaymentJpa add(PaymentJpa p) {
        ReflectionTestUtils.setField(p, "updatedAt", LocalDateTime.now());
        rows.add(p);
        return p;
    }

    private int update(long id, Predicate<PaymentJpa> condition, java.util.function.Consumer<PaymentJpa> set) {
        synchronized (rows) {
            PaymentJpa p = rows.stream().filter(x -> x.getId() == id).findFirst().orElseThrow();
            if (!condition.test(p)) return 0;
            set.accept(p);
            return 1;
        }
    }
}
