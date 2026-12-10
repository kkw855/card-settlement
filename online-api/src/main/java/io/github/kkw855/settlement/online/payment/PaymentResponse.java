package io.github.kkw855.settlement.online.payment;

import io.github.kkw855.settlement.core.payment.CancelStatus;
import io.github.kkw855.settlement.core.payment.Payment;
import io.github.kkw855.settlement.core.payment.PaymentCancel;
import io.github.kkw855.settlement.core.payment.PaymentStatus;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * 결제 응답 (docs/api/openapi.yaml의 Payment). 카드번호는 마스킹 값만 나간다.
 *
 * @param result 마지막 결과. 아직 처리 중(REQUESTED)이면 null
 * @param cancel 조회에서는 가장 최근 취소 시도, 취소 응답에서는 이번 요청의 취소다. 승인 응답과 취소한 적 없는 결제는 null
 */
public record PaymentResponse(
  String txnId,
  PaymentStatus status,
  long amount,
  int installmentMonths,
  String cardMasked,
  String approvalNo,
  OffsetDateTime approvedAt,
  OffsetDateTime requestedAt,
  Result result,
  Cancel cancel
) {

  /**
   * DB 시각은 KST다 (docs/01-erd.md). 응답에는 오프셋을 붙여 받는 쪽이 시간대를 착각하지 않게 한다
   */
  private static final ZoneOffset KST = ZoneOffset.ofHours(9);

  public record Result(String code, String message) {

    /** 결과 코드가 아직 없으면(REQUESTED) null */
    static Result of(String code) {
      return code == null ? null : new Result(code, ResultCodes.message(code));
    }
  }

  /** 취소 시도 (docs/api/openapi.yaml의 Cancel). 결제와 같은 결과 코드 표를 쓴다 */
  public record Cancel(
    String cancelTxnId,
    CancelStatus status,
    long amount,
    String approvalNo,
    OffsetDateTime cancelledAt,
    Result result
  ) {

    static Cancel from(PaymentCancel cancel) {
      return new Cancel(cancel.cancelTxnId(), cancel.status(), cancel.amount(), cancel.approvalNo(),
        kst(cancel.cancelledAt()), Result.of(cancel.resultCode()));
    }
  }

  /** 승인 응답. 취소는 담지 않는다. 재현한 결제가 그사이 취소됐으면 취소 내역은 조회로 본다 */
  static PaymentResponse from(Payment payment) {
    return from(payment, null);
  }

  /** @param cancel 함께 내보낼 취소. 없으면 null */
  static PaymentResponse from(Payment payment, PaymentCancel cancel) {
    return new PaymentResponse(payment.txnId(), payment.status(),
      payment.amount(), payment.installmentMonths(), payment.cardMasked(),
      payment.approvalNo(), kst(payment.approvedAt()), kst(payment.requestedAt()),
      Result.of(payment.resultCode()),
      cancel == null ? null : Cancel.from(cancel));
  }

  private static OffsetDateTime kst(LocalDateTime time) {
    return time == null ? null : time.atOffset(KST);
  }
}
