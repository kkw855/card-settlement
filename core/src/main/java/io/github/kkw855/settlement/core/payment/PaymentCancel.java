package io.github.kkw855.settlement.core.payment;

import java.time.LocalDateTime;

/**
 * 취소 시도 (payment_cancel 테이블). 결제 하나에 여러 번 있을 수 있지만, 결과를 기다리거나 성공한 취소는
 * 결제당 하나다 (uk_payment_cancel_active, docs/01-erd.md).
 *
 * @param cancelId 새로 넣을 때는 null (DB가 IDENTITY로 만든다). 업무 키는 cancelTxnId다
 * @param cancelTxnId 취소의 거래고유번호. 0400과 그 망취소(0420)의 공통부에 들어간다
 * @param approvalNo 취소 승인번호. 0000일 때만 있고, 2002(이미 취소됨)에는 없다
 * @param cancelledAt 0410의 승인일시 (docs/04-batch.md 2장). CANCELLED일 때만 있다
 */
public record PaymentCancel(
  Long cancelId,
  long paymentId,
  String cancelTxnId,
  long amount,
  CancelStatus status,
  String resultCode,
  String approvalNo,
  LocalDateTime cancelledAt
) {

  /** 카드사에 보내기 전에 먼저 저장하는 취소 (docs/03-api.md 5장). */
  public static PaymentCancel requested(long paymentId, String cancelTxnId, long amount) {
    return new PaymentCancel(null, paymentId, cancelTxnId, amount, CancelStatus.REQUESTED,
      null, null, null);
  }
}
