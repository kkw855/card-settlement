package io.github.kkw855.settlement.core.payment;

import java.time.LocalDateTime;
import java.util.Optional;

/** SQL은 resources/mapper/PaymentCancelMapper.xml에 있다. */
public interface PaymentCancelMapper {

  /**
   * 같은 결제에 결과를 기다리거나 성공한 취소 (REQUESTED, UNKNOWN, CANCELLED)가 있으면
   * DuplicateKeyException (uk_payment_cancel_active).
   */
  void insert(PaymentCancel paymentCancel);

  Optional<PaymentCancel> findByCancelTxnId(String cancelTxnId);

  /** 결제의 가장 최근 취소 시도. 결제 응답의 {@code cancel}이 이 값이다 (docs/api/openapi.yaml). */
  Optional<PaymentCancel> findLatestByPaymentId(long paymentId);

  /**
   * REQUESTED -> CANCELLED. 바뀐 행 수를 돌려준다. 0이면 이미 다른 상태다 (I3).
   *
   * <p>결제도 같은 트랜잭션에서 {@link PaymentMapper#cancel}로 바꾼다. 하나만 바뀌면 취소와 결제의 상태가 어긋난다.
   *
   * @param approvalNo 2002(이미 취소됨)면 null
   * @param cancelledAt 0410의 승인일시
   */
  int cancel(String cancelTxnId, String approvalNo, LocalDateTime cancelledAt, String resultCode);

  /**
   * {@code expected} 상태일 때만 {@code next}로 바꾼다. 바뀐 행 수를 돌려준다 (I3).
   *
   * <p>FAILED, UNKNOWN, NET_CANCELLED로 바꿀 때 쓴다. CANCELLED는 취소 일시가 함께 있어야 하므로
   * {@link #cancel}로 바꾼다.
   */
  int changeStatus(String cancelTxnId, CancelStatus expected, CancelStatus next, String resultCode);
}
