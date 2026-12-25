package com.modules.mainapp.payment.repository;

import com.modules.mainapp.payment.entity.PaymentJpa;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface PaymentRepository extends JpaRepository<PaymentJpa, Long> {
    Optional<PaymentJpa> findByStripePaymentIntentId(String stripePaymentIntentId);
    Optional<PaymentJpa> findBySumupCheckoutId(String sumupCheckoutId);
    /** Ultimi pagamenti del locale (dal più recente), al massimo pageable.getPageSize(). */
    List<PaymentJpa> findByIdAgencyOrderByCreatedAtDesc(long idAgency, Pageable pageable);
    /** Pagamenti creati in [from, to) dal più recente: range sull'indice (id_agency, created_at). */
    List<PaymentJpa> findByIdAgencyAndCreatedAtGreaterThanEqualAndCreatedAtLessThanOrderByCreatedAtDesc(
            long idAgency, LocalDateTime from, LocalDateTime to, Pageable pageable);
    List<PaymentJpa> findByIdAgencyAndCreatedAtBetweenAndStatus(long idAgency, LocalDateTime from, LocalDateTime to, String status);
    boolean existsByComandIdAndStatus(String comandId, String status);
    Optional<PaymentJpa> findFirstByComandIdAndStatusOrderByCreatedAtDesc(String comandId, String status);
    List<PaymentJpa> findByComandIdAndStatusInOrderByCreatedAtDesc(String comandId, Collection<String> statuses);
    Optional<PaymentJpa> findByIdAndIdAgency(long id, long idAgency);
    long countByComandId(String comandId);
    List<PaymentJpa> findByComandIdAndIdAgencyOrderByCreatedAtDesc(String comandId, long idAgency);
    /** Autorizzazioni ferme da prima di {@code before} (job di incasso di sicurezza), le più vecchie prima. */
    List<PaymentJpa> findTop200ByStatusAndUpdatedAtLessThanEqualOrderByUpdatedAtAsc(String status, LocalDateTime before);

    /** Pagamenti cambiati nel periodo, i più vecchi prima (riallineamento delle comande). */
    List<PaymentJpa> findByStatusInAndUpdatedAtBetweenOrderByUpdatedAtAsc(Collection<String> statuses, LocalDateTime from, LocalDateTime to);

    /** Transizione condizionale: aggiorna solo se lo stato attuale è tra quelli ammessi (0 = già transitato). */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE PaymentJpa p SET p.status = :status, p.updatedAt = :now " +
            "WHERE p.id = :id AND p.status IN :from")
    int updateStatusIfIn(@Param("id") long id, @Param("from") Collection<String> from,
                         @Param("status") String status, @Param("now") LocalDateTime now);

    /** Come {@link #updateStatusIfIn} verso AUTHORIZED, impostando anche captured_upfront. */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE PaymentJpa p SET p.status = :status, p.capturedUpfront = :upfront, p.updatedAt = :now " +
            "WHERE p.id = :id AND p.status IN :from")
    int authorizeIfIn(@Param("id") long id, @Param("from") Collection<String> from, @Param("status") String status,
                      @Param("upfront") boolean capturedUpfront, @Param("now") LocalDateTime now);

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE PaymentJpa p SET p.sumupTransactionId = :tx, p.updatedAt = :now WHERE p.id = :id")
    int setSumupTransactionId(@Param("id") long id, @Param("tx") String transactionId, @Param("now") LocalDateTime now);

    /** Totale rimborsato finora: non torna mai indietro (0 = ne risulta già uno più alto). */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE PaymentJpa p SET p.refundedCents = :total, p.status = :status, p.updatedAt = :now " +
            "WHERE p.id = :id AND (p.refundedCents IS NULL OR p.refundedCents <= :total)")
    int setRefunded(@Param("id") long id, @Param("total") long totalCents, @Param("status") String status,
                    @Param("now") LocalDateTime now);

    // ── Rimborso dopo l'annullamento dell'ordine (CancellationRefunds) ──

    /** Rimborsi chiesti, non riusciti e da ritentare adesso, i più vecchi prima. */
    List<PaymentJpa> findTop100ByRefundNextAttemptAtLessThanEqualAndRefundFailedAtIsNullAndStatusInOrderByRefundNextAttemptAtAsc(
            LocalDateTime now, Collection<String> statuses);

    /** Chiede il rimborso di ciò che è già stato incassato per la comanda. Ogni pagamento una volta sola. */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE PaymentJpa p SET p.refundRequestedAt = :now, p.refundNextAttemptAt = :now, p.refundAttempts = 0, " +
            "p.updatedAt = :now WHERE p.comandId = :comandId AND p.refundRequestedAt IS NULL " +
            "AND (p.status IN ('COMPLETED', 'PARTIALLY_REFUNDED') OR (p.status = 'AUTHORIZED' AND p.capturedUpfront = true))")
    int requestRefund(@Param("comandId") String comandId, @Param("now") LocalDateTime now);

    /** Prenota il tentativo successivo ad {@code attempts}: 1 per una sola istanza, 0 per tutte le altre. */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE PaymentJpa p SET p.refundAttempts = :attempts + 1, p.refundNextAttemptAt = :next " +
            "WHERE p.id = :id AND p.refundAttempts = :attempts AND p.refundNextAttemptAt <= :now " +
            "AND p.refundRequestedAt IS NOT NULL AND p.refundFailedAt IS NULL AND p.status <> 'REFUNDED'")
    int claimRefundAttempt(@Param("id") long id, @Param("attempts") int attempts, @Param("now") LocalDateTime now,
                           @Param("next") LocalDateTime next);

    /** Tentativo non riuscito; {@code failedAt} valorizzato = era l'ultimo. */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE PaymentJpa p SET p.refundError = :error, p.refundFailedAt = :failedAt WHERE p.id = :id AND p.status <> 'REFUNDED'")
    int setRefundError(@Param("id") long id, @Param("error") String error, @Param("failedAt") LocalDateTime failedAt);

    /** L'ordine non è più annullato: il rimborso non serve più. */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE PaymentJpa p SET p.refundRequestedAt = NULL, p.refundNextAttemptAt = NULL, p.refundFailedAt = NULL, " +
            "p.refundError = NULL WHERE p.id = :id AND p.status <> 'REFUNDED'")
    int dropRefundRequest(@Param("id") long id);
}
