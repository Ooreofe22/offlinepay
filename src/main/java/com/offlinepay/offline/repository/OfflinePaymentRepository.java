package com.offlinepay.offline.repository;

import com.offlinepay.offline.model.FraudFlag;
import com.offlinepay.offline.model.OfflinePayment;
import com.offlinepay.offline.model.PaymentStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;

import java.util.List;
import java.util.Optional;

public interface OfflinePaymentRepository extends JpaRepository<OfflinePayment, Long> {

    Optional<OfflinePayment> findByPaymentId(String paymentId);

    List<OfflinePayment> findByPayerDeviceIdAndCounter(long payerDeviceId, long counter);

    List<OfflinePayment> findByPayerUserIdOrReceiverUserIdOrderBySettledAtDesc(String payerUserId, String receiverUserId);

    List<OfflinePayment> findByFraudFlagNotOrderBySettledAtDesc(FraudFlag flag);

    List<OfflinePayment> findAllByOrderBySettledAtDesc();

    long countByFraudFlag(FraudFlag flag);

    @Query("SELECT COALESCE(SUM(p.amountKobo), 0) FROM OfflinePayment p WHERE p.status = com.offlinepay.offline.model.PaymentStatus.SETTLED")
    long totalVolumeKobo();

    long countByStatus(PaymentStatus status);

    @Query("SELECT COALESCE(SUM(p.amountKobo), 0) FROM OfflinePayment p WHERE p.status = com.offlinepay.offline.model.PaymentStatus.ON_HOLD")
    long onHoldTotalKobo();

    List<OfflinePayment> findAllByOrderByIdDesc();

    List<OfflinePayment> findByPayerUserIdOrReceiverUserIdOrderByIdDesc(String payerUserId, String receiverUserId);

    /** Read without loading the entity, so a later locked read is never served a stale cached copy. */
    @Query("SELECT p.status FROM OfflinePayment p WHERE p.paymentId = :paymentId")
    Optional<PaymentStatus> findStatus(@Param("paymentId") String paymentId);

    @Query("SELECT p.receiverUserId FROM OfflinePayment p WHERE p.id = :id")
    Optional<String> findReceiverUserId(@Param("id") Long id);

    @Query("SELECT p.payerUserId FROM OfflinePayment p WHERE p.id = :id")
    Optional<String> findPayerUserId(@Param("id") Long id);

    /** B3: how many different FROZEN devices have paid this user. */
    @Query("SELECT COUNT(DISTINCT p.payerDeviceId) FROM OfflinePayment p, Device d WHERE d.id = p.payerDeviceId "
            + "AND d.status = com.offlinepay.offline.model.DeviceStatus.FROZEN AND p.receiverUserId = :userId")
    long countFrozenPayersOf(@Param("userId") String userId);

    /** B3: flagged credits whose 48-hour hold is over. */
    @Query("SELECT p.id FROM OfflinePayment p WHERE p.receiverCreditHeldUntil <= :now AND p.receiverCreditReleased = false "
            + "AND p.status = com.offlinepay.offline.model.PaymentStatus.SETTLED")
    List<Long> findHeldCreditsDue(@Param("now") Instant now);

    /** C: unclaimed payments past their deadline (certificate expiry + grace). */
    @Query("SELECT p.id FROM OfflinePayment p WHERE p.status = com.offlinepay.offline.model.PaymentStatus.ON_HOLD "
            + "AND p.certificateExpiresAt < :expiredBefore")
    List<Long> findUnclaimedDue(@Param("expiredBefore") Instant expiredBefore);

    @Query("SELECT p.id FROM OfflinePayment p WHERE p.status = com.offlinepay.offline.model.PaymentStatus.ON_HOLD "
            + "AND p.certificateExpiresAt < :expiredBefore AND p.payerUserId = :payerUserId")
    List<Long> findUnclaimedDueFor(@Param("payerUserId") String payerUserId, @Param("expiredBefore") Instant expiredBefore);
}
