package com.orders.messages.orders_demo.app.payment.internal.refund;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;

/** Stores refunds and supports reuse of existing operations. */
public interface PaymentRefundRepository extends JpaRepository<PaymentRefundEntity, UUID> {

    /** Finds the local refund associated with a stable operation key. */
    Optional<PaymentRefundEntity> findByIdempotencyKey(String idempotencyKey);

    /** Locks a refund until the caller's transaction commits or rolls back. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select refund from PaymentRefundEntity refund where refund.id = :id")
    Optional<PaymentRefundEntity> findByIdForUpdate(@Param("id") UUID id);
}
