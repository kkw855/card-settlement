package io.github.kkw855.settlement.online.payment;

import io.github.kkw855.settlement.core.merchant.Merchant;
import io.github.kkw855.settlement.core.merchant.MerchantStatus;
import io.github.kkw855.settlement.core.payment.*;
import io.github.kkw855.settlement.online.card.*;
import io.github.kkw855.settlement.online.card.CancelGateway.Result;
import io.github.kkw855.settlement.online.error.ApiException;
import io.github.kkw855.settlement.online.error.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 전체 취소 (docs/03-api.md 5장).
 *
 * <pre>
 * 1. 취소를 REQUESTED로 저장 (커밋) ← 결과를 기다리거나 성공한 취소가 있으면 DuplicateKeyException → 재현 또는 409
 * 2. 카드사 호출 (트랜잭션 없음) ← 최대 4초
 * 3. 결과 반영 ← 성공이면 취소와 결제를 한 트랜잭션으로 CANCELLED. 결과를 모르면 UNKNOWN (커밋)
 * 4. 망취소 (트랜잭션 없음) ← UNKNOWN일 때만. 0420이 가리키는 원거래는 이 취소다 (원전문구분코드 0400)
 * 5. 망취소 결과 반영 (커밋) ← 취소만 NET_CANCELLED. 결제는 APPROVED 그대로라 다시 취소할 수 있다
 * </pre>
 *
 * <p>{@link ApprovalService}와 같은 이유로 클래스에 {@code @Transactional}을 붙이지 않는다.
 * 두 테이블을 함께 바꾸는 3번의 성공만 {@link TransactionTemplate}으로 묶는다.
 */
@Service
public class CancelService {

  private static final Logger log = LoggerFactory.getLogger(CancelService.class);

  private final PaymentQueryService paymentQueryService;
  private final PaymentMapper paymentMapper;
  private final PaymentCancelMapper paymentCancelMapper;
  private final TxnIdGenerator txnIdGenerator;
  private final CancelGateway gateway;
  private final NetCanceller netCanceller;
  private final TransactionTemplate transactionTemplate;

  public CancelService(PaymentQueryService paymentQueryService, PaymentMapper paymentMapper,
                       PaymentCancelMapper paymentCancelMapper, TxnIdGenerator txnIdGenerator,
                       CancelGateway gateway, NetCanceller netCanceller, TransactionTemplate transactionTemplate) {
    this.paymentQueryService = paymentQueryService;
    this.paymentMapper = paymentMapper;
    this.paymentCancelMapper = paymentCancelMapper;
    this.txnIdGenerator = txnIdGenerator;
    this.gateway = gateway;
    this.netCanceller = netCanceller;
    this.transactionTemplate = transactionTemplate;
  }

  public CancelOutcome cancel(Merchant merchant, String txnId, long amount) {
    if (merchant.status() == MerchantStatus.SUSPENDED) { // 조회는 허용하고 승인·취소만 막는다 (docs/03-api.md 6장)
      throw new ApiException(ErrorCode.MERCHANT_SUSPENDED, "정지된 가맹점은 취소를 요청할 수 없다");
    }
    Payment payment = paymentQueryService.get(merchant, txnId); // 없거나 다른 가맹점의 결제면 404
    if (amount != payment.amount()) {
      throw new ApiException(ErrorCode.CANCEL_AMOUNT_MISMATCH, "취소 금액이 결제 금액과 다르다 (전체 취소만 가능)");
    }
    if (payment.status() != PaymentStatus.APPROVED && payment.status() != PaymentStatus.CANCELLED) {
      throw new ApiException(
        ErrorCode.NOT_CANCELLABLE,
        "승인된 결제만 취소할 수 있다. 현재 상태: " + payment.status(),
        Map.of("currentStatus", payment.status()) // 가맹점이 상태로 분기할 수 있게 응답에 담는다 (docs/api/openapi.yaml)
      );
    }

    // 1. 먼저 저장한다. 이미 취소된 결제도 여기서 유니크 인덱스에 걸린다 (CANCELLED 취소가 있으므로).
    //    상태를 보고 따로 분기하지 않는다. 확인과 저장 사이에 다른 요청이 끼어도 인덱스가 하나만 들여보낸다
    String cancelTxnId = txnIdGenerator.next();
    try {
      paymentCancelMapper.insert(PaymentCancel.requested(payment.paymentId(), cancelTxnId, amount));
    } catch (DuplicateKeyException e) {
      return replay(txnId);
    }

    // 2. 카드사 호출 (트랜잭션 밖)
    Result result = gateway.cancel(new CancelRequest(cancelTxnId, payment.txnId(),
      payment.approvalNo(), payment.approvedAt().toLocalDate(), merchant.merchantNo(), amount));

    // 3. 결과 반영
    switch (result) {
      case Result.Cancelled(String approvalNo, LocalDateTime cancelledAt) ->
        markCancelled(payment.paymentId(), cancelTxnId, approvalNo, cancelledAt, ResultCodes.OK);
      case Result.AlreadyCancelled(LocalDateTime cancelledAt) ->
        markCancelled(payment.paymentId(), cancelTxnId, null, cancelledAt, ResultCodes.ALREADY_CANCELLED);
      case Result.Rejected(String responseCode) ->
        changeStatus(cancelTxnId, CancelStatus.REQUESTED, CancelStatus.FAILED, responseCode);
      case Result.NotSent() ->
        changeStatus(cancelTxnId, CancelStatus.REQUESTED, CancelStatus.FAILED, ResultCodes.NOT_SENT);
      case Result.Unknown(String reason) -> {
        log.warn("카드사 취소 응답을 확인하지 못했다: cancelTxnId={}, 이유={}", cancelTxnId, reason);
        // 망취소는 최대 23초 걸린다. 그사이 앱이 멈춰도 "결과 모름"이 기록에 남도록 먼저 커밋한다
        changeStatus(cancelTxnId, CancelStatus.REQUESTED, CancelStatus.UNKNOWN, ResultCodes.UNRESOLVED);
      }
    }

    // 4~5. 결과를 모르면 망취소로 정리한다
    if (result instanceof Result.Unknown) {
      netCancel(cancelTxnId, merchant.merchantNo(), amount);
    }

    return new CancelOutcome(paymentMapper.findByTxnId(txnId).orElseThrow(),
      paymentCancelMapper.findByCancelTxnId(cancelTxnId).orElseThrow());
  }

  /**
   * 결과를 기다리거나 성공한 취소가 이미 있다. 성공했으면 카드사에 다시 보내지 않고 그 결과를 돌려주고,
   * 아니면 409다 (docs/03-api.md 5장).
   *
   * <p>결제를 다시 읽는다. 처음 읽은 뒤 다른 요청의 취소가 성공했을 수 있다. 거래고유번호는 시퀀스로 만들어
   * 겹치지 않으므로, INSERT를 막은 것은 결제당 하나만 허용하는 인덱스 (uk_payment_cancel_active)다.
   */
  private CancelOutcome replay(String txnId) {
    Payment payment = paymentMapper.findByTxnId(txnId).orElseThrow();
    if (payment.status() != PaymentStatus.CANCELLED) {
      throw new ApiException(ErrorCode.CANCEL_PENDING, "결과를 기다리는 이전 취소가 있다");
    }
    return new CancelOutcome(payment,
      paymentCancelMapper.findLatestByPaymentId(payment.paymentId()).orElseThrow());
  }

  /**
   * 취소와 결제를 한 트랜잭션으로 CANCELLED로 바꾼다. 둘 중 하나라도 바뀌지 않으면 예외를 던지고,
   * TransactionTemplate이 롤백한다.
   */
  private void markCancelled(long paymentId, String cancelTxnId, String approvalNo,
                             LocalDateTime cancelledAt, String resultCode) {
    transactionTemplate.executeWithoutResult(tx -> {
      int cancelUpdated = paymentCancelMapper.cancel(cancelTxnId, approvalNo, cancelledAt, resultCode);
      int paymentUpdated = paymentMapper.cancel(paymentId);
      if (cancelUpdated != 1 || paymentUpdated != 1) {
        throw new IllegalStateException("취소와 결제를 함께 CANCELLED로 바꾸지 못했다: " + cancelTxnId);
      }
    });
  }

  /**
   * 취소가 무효로 확인되면 NET_CANCELLED(P002). 끝내 확인하지 못하면 UNKNOWN(P003) 그대로 둔다.
   */
  private void netCancel(String cancelTxnId, String merchantNo, long amount) {
    switch (netCanceller.netCancel(new NetCancelRequest(cancelTxnId, "0400", merchantNo, amount))) {
      case NetCancelGateway.Result.Voided() ->
        changeStatus(cancelTxnId, CancelStatus.UNKNOWN, CancelStatus.NET_CANCELLED, ResultCodes.NET_CANCELLED);
      case NetCancelGateway.Result.Failed(String reason) ->
        log.error("취소의 망취소를 확인하지 못했다. UNKNOWN으로 남긴다: cancelTxnId={}, 이유={}", cancelTxnId, reason);
    }
  }

  private void changeStatus(String cancelTxnId, CancelStatus expected, CancelStatus next, String resultCode) {
    if (paymentCancelMapper.changeStatus(cancelTxnId, expected, next, resultCode) != 1) {
      throw new IllegalStateException(expected + "가 아닌 취소를 " + next + "로 바꾸려 했다: " + cancelTxnId);
    }
  }
}
