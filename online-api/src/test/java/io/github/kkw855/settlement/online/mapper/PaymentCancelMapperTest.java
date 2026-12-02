package io.github.kkw855.settlement.online.mapper;

import io.github.kkw855.settlement.core.merchant.MerchantMapper;
import io.github.kkw855.settlement.core.payment.*;
import io.github.kkw855.settlement.online.IntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.EnumSource.Mode.EXCLUDE;

/**
 * 취소 매퍼를 실제 Oracle로 확인한다. 테스트가 끝나면 롤백한다.
 *
 * <p>Z2와 Z3는 같은 상태 목록을 한쪽은 포함(INCLUDE), 한쪽은 제외(EXCLUDE)로 쓴다. 그래서 취소 상태
 * 다섯 개가 빠짐없이, 겹치지 않고 둘 중 한 곳에서 확인된다. 목록을 바꿀 때는 두 곳을 함께 바꾼다.
 */
@Transactional
class PaymentCancelMapperTest extends IntegrationTest {

  private static final LocalDateTime CANCELLED_AT = TestData.NOW.plusHours(4);

  @Autowired
  MerchantMapper merchantMapper;
  @Autowired
  PaymentMapper paymentMapper;
  @Autowired
  PaymentCancelMapper paymentCancelMapper;
  @Autowired
  TxnIdGenerator txnIdGenerator;

  long merchantId;
  long paymentId;

  @BeforeEach
  void approvedPayment() {
    merchantMapper.insert(TestData.merchant("M000000001", "k".repeat(64)));
    merchantId = merchantMapper.findByMerchantNo("M000000001").orElseThrow().merchantId();
    paymentId = approvedPayment("key-1");
  }

  @Test
  @DisplayName("Z1 REQUESTED로 넣고 취소 번호로 찾는다. 결과 컬럼은 비어 있다")
  void insertAndFind() {
    String cancelTxnId = txnIdGenerator.next();
    paymentCancelMapper.insert(PaymentCancel.requested(paymentId, cancelTxnId, 10_000));

    PaymentCancel found = paymentCancelMapper.findByCancelTxnId(cancelTxnId).orElseThrow();

    assertThat(found.cancelId()).isNotNull();
    assertThat(found).isEqualTo(new PaymentCancel(found.cancelId(), paymentId, cancelTxnId, 10_000,
      CancelStatus.REQUESTED, null, null, null));
  }

  @ParameterizedTest(name = "이전 취소가 {0}")
  @EnumSource(names = {"REQUESTED", "UNKNOWN", "CANCELLED"})
  @DisplayName("Z2 결과를 기다리거나 성공한 취소가 있으면 새 취소는 DuplicateKeyException" +
    " (uk_payment_cancel_active)")
  void blocksSecondActiveCancel(CancelStatus previous) {
    insertCancel(previous);
    PaymentCancel next = PaymentCancel.requested(paymentId, txnIdGenerator.next(), 10_000);

    assertThatThrownBy(() -> paymentCancelMapper.insert(next))
      .isInstanceOf(DuplicateKeyException.class)
      .hasMessageContaining("UK_PAYMENT_CANCEL_ACTIVE"); // 취소 번호 중복 (UK_PAYMENT_CANCEL_TXN_ID)에 막혀도 통과하지 않게
  }

  @ParameterizedTest(name = "이전 취소가 {0}")
  @EnumSource(names = {"REQUESTED", "UNKNOWN", "CANCELLED"}, mode = EXCLUDE)
  @DisplayName("Z3 실패로 끝난 취소 뒤에는 같은 결제를 다시 취소할 수 있다")
  void allowsRetryAfterClosedCancel(CancelStatus previous) {
    insertCancel(previous);
    String cancelTxnId = txnIdGenerator.next();

    paymentCancelMapper.insert(PaymentCancel.requested(paymentId, cancelTxnId, 10_000));

    assertThat(paymentCancelMapper.findByCancelTxnId(cancelTxnId)).isPresent();
  }

  @ParameterizedTest(name = "응답코드 {0}, 승인번호 {1}")
  @CsvSource(value = {"0000, 30000002", "2002, NULL"}, nullValues = "NULL")
  @DisplayName("Z4 REQUESTED일 때만 CANCELLED로 바뀐다. 2002는 승인번호 없이 기록한다 (I3)")
  void cancelsOnlyFromRequested(String responseCode, String approvalNo) {
    String cancelTxnId = insertCancel(CancelStatus.REQUESTED);

    assertThat(paymentCancelMapper.cancel(cancelTxnId, approvalNo, CANCELLED_AT, responseCode))
      .isEqualTo(1);
    assertThat(paymentCancelMapper.cancel(cancelTxnId, "30000009", CANCELLED_AT.plusSeconds(1), "0000"))
      .isZero();

    PaymentCancel cancelled = paymentCancelMapper.findByCancelTxnId(cancelTxnId).orElseThrow();
    assertThat(cancelled).isEqualTo(new PaymentCancel(cancelled.cancelId(), paymentId, cancelTxnId, 10_000,
      CancelStatus.CANCELLED, responseCode, approvalNo, CANCELLED_AT));
  }

  @Test
  @DisplayName("Z5 기대한 상태가 아니면 바꾸지 않는다 (I3)")
  void changesStatusOnlyFromExpected() {
    String cancelTxnId = insertCancel(CancelStatus.REQUESTED);

    assertThat(paymentCancelMapper.changeStatus(cancelTxnId, CancelStatus.UNKNOWN, CancelStatus.NET_CANCELLED, "P002"))
      .isZero();
    assertThat(paymentCancelMapper.changeStatus(cancelTxnId, CancelStatus.REQUESTED, CancelStatus.UNKNOWN, "P003"))
      .isEqualTo(1);

    PaymentCancel unknown = paymentCancelMapper.findByCancelTxnId(cancelTxnId).orElseThrow();
    assertThat(unknown.status()).isEqualTo(CancelStatus.UNKNOWN);
    assertThat(unknown.resultCode()).isEqualTo("P003");

    assertThat(paymentCancelMapper.changeStatus(cancelTxnId, CancelStatus.UNKNOWN, CancelStatus.NET_CANCELLED, "P002"))
      .isEqualTo(1); // 첫 호출과 같은 인자다. 이번에는 UNKNOWN이라 바뀐다

    PaymentCancel netCancelled = paymentCancelMapper.findByCancelTxnId(cancelTxnId).orElseThrow();
    assertThat(netCancelled.status()).isEqualTo(CancelStatus.NET_CANCELLED);
    assertThat(netCancelled.resultCode()).isEqualTo("P002");
  }

  @Test
  @DisplayName("Z6 결제의 가장 최근 취소 시도를 돌려준다. 취소가 없는 결제는 빈 값")
  void findsLatestAttempt() {
    long otherPaymentId = approvedPayment("key-2");
    insertCancel(CancelStatus.FAILED);
    String latest = insertCancel(CancelStatus.REQUESTED);

    assertThat(paymentCancelMapper.findLatestByPaymentId(paymentId))
      .map(PaymentCancel::cancelTxnId).hasValue(latest);
    assertThat(paymentCancelMapper.findLatestByPaymentId(otherPaymentId)).isEmpty();
  }

  private long approvedPayment(String idempotencyKey) {
    String txnId = txnIdGenerator.next();
    paymentMapper.insert(TestData.requested(txnId, merchantId, idempotencyKey));
    paymentMapper.approve(txnId, "30000001", TestData.NOW.plusSeconds(1), "0000");
    return paymentMapper.findByTxnId(txnId).orElseThrow().paymentId();
  }

  /**
   * 상태를 정해서 바로 넣는다. Z2·Z3·Z6은 결과 컬럼을 보지 않으므로 비워 둔다.
   */
  private String insertCancel(CancelStatus status) {
    String cancelTxnId = txnIdGenerator.next();
    paymentCancelMapper.insert(new PaymentCancel(null, paymentId, cancelTxnId, 10_000,
      status, null, null, null));
    return cancelTxnId;
  }
}
