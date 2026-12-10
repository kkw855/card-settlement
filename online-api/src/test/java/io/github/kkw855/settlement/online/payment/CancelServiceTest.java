package io.github.kkw855.settlement.online.payment;

import io.github.kkw855.settlement.codec.MessageReader;
import io.github.kkw855.settlement.core.merchant.Merchant;
import io.github.kkw855.settlement.core.merchant.MerchantMapper;
import io.github.kkw855.settlement.core.merchant.MerchantStatus;
import io.github.kkw855.settlement.core.message.MessageLog;
import io.github.kkw855.settlement.core.message.MessageLogMapper;
import io.github.kkw855.settlement.core.payment.*;
import io.github.kkw855.settlement.online.IntegrationTest;
import io.github.kkw855.settlement.online.card.CardCompanyClient;
import io.github.kkw855.settlement.online.card.CardCompanyClient.Outcome;
import io.github.kkw855.settlement.online.error.ApiException;
import io.github.kkw855.settlement.online.error.ErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static io.github.kkw855.settlement.online.card.CardMessageLayouts.*;
import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.params.provider.EnumSource.Mode.EXCLUDE;
import static org.mockito.Mockito.*;

/**
 * 취소 처리를 실제 Oracle로 확인한다. 카드사 클라이언트만 가짜로 바꿔 응답을 고른다.
 *
 * <p>{@link ApprovalServiceTest}처럼 {@code @Transactional}을 붙이지 않는다. 테스트마다 새 가맹점을 만든다.
 */
class CancelServiceTest extends IntegrationTest {
  private static final long AMOUNT = 10_000;
  private static final LocalDateTime PAYMENT_APPROVED_AT = LocalDateTime.of(2026,
    10, 8, 10, 30, 1); // 원거래 승인일시
  private static final LocalDateTime CANCELLED_AT = LocalDateTime.of(2026,
    10, 8, 15, 0, 2); // 0410 승인일시

  @MockitoBean
  CardCompanyClient cardCompanyClient;
  @MockitoSpyBean
  PaymentQueryService paymentQueryService; // U9에서만 동작을 바꾼다. 나머지 테스트에서는 원래대로 돈다

  @Autowired
  MerchantMapper merchantMapper;
  @Autowired
  PaymentMapper paymentMapper;
  @Autowired
  PaymentCancelMapper paymentCancelMapper;
  @Autowired
  MessageLogMapper messageLogMapper;
  @Autowired
  TxnIdGenerator txnIdGenerator;
  @Autowired
  DataSource dataSource;
  @Autowired
  CancelService cancelService;

  Merchant merchant;

  @BeforeEach
  void newMerchant() {
    merchant = insertMerchant(MerchantStatus.ACTIVE);
  }

  @ParameterizedTest(name = "응답코드 {0}, 승인번호 {1}")
  @CsvSource(value = {"0000, 30000002", "2002, NULL"}, nullValues = "NULL")
  @DisplayName("U1 카드사가 취소했거나(0000) 이미 취소된 거래(2002)면 취소와 결제가 함께 CANCELLED")
  void cancels(String responseCode, String approvalNo) {
    respondWith(responseCode, approvalNo);
    Payment payment = approvedPayment(merchant);

    CancelOutcome outcome = cancel(payment);

    PaymentCancel cancel = outcome.cancel();
    assertThat(cancel).isEqualTo(new PaymentCancel(cancel.cancelId(), payment.paymentId(), cancel.cancelTxnId(),
      AMOUNT, CancelStatus.CANCELLED, responseCode, approvalNo, CANCELLED_AT));
    assertThat(outcome.payment().status()).isEqualTo(PaymentStatus.CANCELLED);
  }

  @Test
  @DisplayName("U2 0400은 새 취소 번호로 보내고, 원거래를 거래고유번호·승인번호·승인일자·가맹점번호로 가리킨다")
  void sendsCancelRequest() {
    respondWith("0000", "30000002");
    Payment payment = approvedPayment(merchant);

    String cancelTxnId = cancel(payment).cancel().cancelTxnId();

    ArgumentCaptor<byte[]> sent = ArgumentCaptor.forClass(byte[].class);
    verify(cardCompanyClient).send(sent.capture());
    MessageReader request = CANCEL_REQUEST.reader(sent.getValue());
    assertThat(request.getText(TXN_ID)).isEqualTo(cancelTxnId).isNotEqualTo(payment.txnId());
    assertThat(request.getText(ORIGINAL_TXN_ID)).isEqualTo(payment.txnId());
    assertThat(request.getText(ORIGINAL_APPROVAL_NO)).isEqualTo("30000001");
    assertThat(request.getDigits(ORIGINAL_APPROVED_DATE)).isEqualTo("20261008");
    assertThat(request.getText(CANCEL_MERCHANT_NO)).isEqualTo(merchant.merchantNo());
    assertThat(request.getLong(CANCEL_AMOUNT)).isEqualTo(AMOUNT);
    assertThat(messageLogMapper.findByTxnId(cancelTxnId))
      .extracting(MessageLog::msgType, MessageLog::direction)
      .containsExactly(tuple("0400", "SEND"), tuple("0410", "RECV"));
  }

  @Test
  @DisplayName("U3 카드사가 거절하면 취소만 FAILED(카드사 응답코드)이고 결제는 APPROVED다. 다시 취소할 수 있다")
  void failsAndAllowsRetry() {
    Payment payment = approvedPayment(merchant);

    respondWith("2001", null);
    CancelOutcome rejected = cancel(payment);
    respondWith("0000", "30000002");
    CancelOutcome retried = cancel(payment);

    assertThat(rejected.cancel().status()).isEqualTo(CancelStatus.FAILED);
    assertThat(rejected.cancel().resultCode()).isEqualTo("2001");
    assertThat(rejected.payment().status()).isEqualTo(PaymentStatus.APPROVED);
    assertThat(retried.cancel().status()).isEqualTo(CancelStatus.CANCELLED);
    assertThat(retried.cancel().cancelTxnId()).isNotEqualTo(rejected.cancel().cancelTxnId());
  }

  @Test
  @DisplayName("U4 연결 실패는 망취소 없이 FAILED(P001)")
  void notSent() {
    when(cardCompanyClient.send(any())).thenReturn(new Outcome.NotSent(new ConnectException("refused")));

    CancelOutcome outcome = cancel(approvedPayment(merchant));

    assertThat(outcome.cancel().status()).isEqualTo(CancelStatus.FAILED);
    assertThat(outcome.cancel().resultCode()).isEqualTo("P001");
    assertThat(outcome.payment().status()).isEqualTo(PaymentStatus.APPROVED);
    verify(cardCompanyClient).send(any()); // 0400 한 번뿐. 0420을 보내지 않는다
  }

  @Test
  @DisplayName("U5 응답 타임아웃: 이 취소를 가리키는 0420(원전문구분코드 0400)을 보내고, 무효가 확인되면 NET_CANCELLED(P002). 결제는 APPROVED")
  void netCancelsOnTimeout() {
    cardCompanyAnswers(request -> new Outcome.Unknown(new SocketTimeoutException("Read timed out")));

    CancelOutcome outcome = cancel(approvedPayment(merchant));

    assertThat(outcome.cancel().status()).isEqualTo(CancelStatus.NET_CANCELLED);
    assertThat(outcome.cancel().resultCode()).isEqualTo("P002");
    assertThat(outcome.payment().status()).isEqualTo(PaymentStatus.APPROVED);

    ArgumentCaptor<byte[]> sent = ArgumentCaptor.forClass(byte[].class);
    verify(cardCompanyClient, times(2)).send(sent.capture()); // 0400, 0420
    MessageReader netCancel = NET_CANCEL_REQUEST.reader(sent.getAllValues().get(1));
    assertThat(netCancel.getText(ORIGINAL_TXN_ID)).isEqualTo(outcome.cancel().cancelTxnId()); // 결제가 아니라 이 취소
    assertThat(netCancel.getDigits(ORIGINAL_MSG_TYPE)).isEqualTo("0400");
    assertThat(netCancel.getText(NET_CANCEL_MERCHANT_NO)).isEqualTo(merchant.merchantNo());
    assertThat(netCancel.getLong(NET_CANCEL_AMOUNT)).isEqualTo(AMOUNT);
  }

  @Test
  @DisplayName("U6 망취소도 끝내 확인하지 못하면 UNKNOWN(P003). 0420은 최초 1회 + 재시도 3회, 취소 번호로 로그가 남는다")
  void staysUnknownWhenNetCancelFails() {
    when(cardCompanyClient.send(any())).thenReturn(new Outcome.Unknown(new SocketTimeoutException("Read timed out")));

    CancelOutcome outcome = cancel(approvedPayment(merchant));

    assertThat(outcome.cancel().status()).isEqualTo(CancelStatus.UNKNOWN);
    assertThat(outcome.cancel().resultCode()).isEqualTo("P003");
    assertThat(messageLogMapper.findByTxnId(outcome.cancel().cancelTxnId()))
      .extracting(MessageLog::msgType)
      .containsExactly("0400", "0420", "0420", "0420", "0420");
  }

  @Test
  @DisplayName("U7 이미 취소된 결제는 카드사에 다시 보내지 않고 그 취소를 돌려준다")
  void replaysCancelledPayment() {
    respondWith("0000", "30000002");
    Payment payment = approvedPayment(merchant);

    CancelOutcome first = cancel(payment);
    CancelOutcome second = cancel(payment);

    assertThat(second).isEqualTo(first);
    verify(cardCompanyClient, times(1)).send(any());
  }

  @ParameterizedTest(name = "이전 취소가 {0}")
  @EnumSource(names = {"REQUESTED", "UNKNOWN"})
  @DisplayName("U8 결과를 기다리는 이전 취소가 있으면 CANCEL_PENDING. 카드사에 보내지 않는다")
  void rejectsWhilePreviousCancelPending(CancelStatus previous) {
    Payment payment = approvedPayment(merchant);
    paymentCancelMapper.insert(new PaymentCancel(null, payment.paymentId(), txnIdGenerator.next(), AMOUNT,
      previous, null, null, null)); // 다른 요청의 취소가 남아 있는 상태를 만든다

    assertThatThrownBy(() -> cancel(payment))
      .isInstanceOfSatisfying(ApiException.class,
        e -> assertThat(e.code()).isEqualTo(ErrorCode.CANCEL_PENDING));
    verify(cardCompanyClient, never()).send(any());
  }

  @Test
  @DisplayName("U9 결제를 확인한 뒤 저장하기 전에 다른 요청이 취소를 끝냈으면, 409가 아니라 그 취소를 돌려준다")
  void returnsCancelThatWonTheRace() {
    Payment payment = approvedPayment(merchant);
    String winner = txnIdGenerator.next();
    doAnswer(invocation -> {
      Object approved = invocation.callRealMethod(); // 이 요청은 APPROVED를 본다
      paymentCancelMapper.insert(PaymentCancel.requested(payment.paymentId(), winner, AMOUNT)); // 그 직후 다른 요청이 끝낸다
      paymentCancelMapper.cancel(winner, "30000002", CANCELLED_AT, "0000");
      paymentMapper.cancel(payment.paymentId());
      return approved;
    }).when(paymentQueryService).get(any(), any());

    CancelOutcome outcome = cancel(payment);

    assertThat(outcome.payment().status()).isEqualTo(PaymentStatus.CANCELLED);
    assertThat(outcome.cancel().cancelTxnId()).isEqualTo(winner);
    verify(cardCompanyClient, never()).send(any());
  }

  @ParameterizedTest(name = "결제가 {0}")
  @EnumSource(names = {"APPROVED", "CANCELLED"}, mode = EXCLUDE)
  @DisplayName("U10 승인된 결제가 아니면 NOT_CANCELLABLE과 현재 상태(currentStatus). 취소를 저장하지도 보내지도 않는다")
  void rejectsPaymentNotApproved(PaymentStatus status) {
    Payment payment = paymentIn(status);

    assertThatThrownBy(() -> cancel(payment))
      .isInstanceOfSatisfying(ApiException.class,
        e -> {
          assertThat(e.code()).isEqualTo(ErrorCode.NOT_CANCELLABLE);
          assertThat(e.properties()).isEqualTo(Map.of("currentStatus", status)); // 응답의 currentStatus가 된다
        });
    assertThat(paymentCancelMapper.findLatestByPaymentId(payment.paymentId())).isEmpty();
    verify(cardCompanyClient, never()).send(any());
  }

  @ParameterizedTest(name = "결제가 {0}")
  @EnumSource(names = {"APPROVED", "CANCELLED"})
  @DisplayName("U11 취소 금액이 결제 금액과 다르면 CANCEL_AMOUNT_MISMATCH. 이미 취소된 결제도 재현하지 않고 거절한다")
  void rejectsDifferentAmount(PaymentStatus status) {
    Payment payment = approvedPayment(merchant);
    if (status == PaymentStatus.CANCELLED) {
      paymentMapper.cancel(payment.paymentId());
    }

    assertThatThrownBy(() -> cancelService.cancel(merchant, payment.txnId(), AMOUNT - 1))
      .isInstanceOfSatisfying(ApiException.class,
        e -> assertThat(e.code()).isEqualTo(ErrorCode.CANCEL_AMOUNT_MISMATCH));
    assertThat(paymentCancelMapper.findLatestByPaymentId(payment.paymentId())).isEmpty();
    verify(cardCompanyClient, never()).send(any());
  }

  @Test
  @DisplayName("U12 다른 가맹점의 결제는 PAYMENT_NOT_FOUND. 없는 결제와 똑같이 답한다")
  void hidesOtherMerchantsPayment() {
    Payment othersPayment = approvedPayment(insertMerchant(MerchantStatus.ACTIVE));

    assertThatThrownBy(() -> cancel(othersPayment))
      .isInstanceOfSatisfying(ApiException.class,
        e -> assertThat(e.code()).isEqualTo(ErrorCode.PAYMENT_NOT_FOUND));
    assertThat(paymentCancelMapper.findLatestByPaymentId(othersPayment.paymentId())).isEmpty();
  }

  @Test
  @DisplayName("U13 정지된 가맹점은 MERCHANT_SUSPENDED. 저장도 전송도 하지 않는다")
  void rejectsSuspendedMerchant() {
    merchant = insertMerchant(MerchantStatus.SUSPENDED);
    Payment payment = approvedPayment(merchant);

    assertThatThrownBy(() -> cancel(payment))
      .isInstanceOfSatisfying(ApiException.class,
        e -> assertThat(e.code()).isEqualTo(ErrorCode.MERCHANT_SUSPENDED));
    assertThat(paymentCancelMapper.findLatestByPaymentId(payment.paymentId())).isEmpty();
    verify(cardCompanyClient, never()).send(any());
  }

  @Test
  @DisplayName("U14 카드사를 기다리는 동안에는 트랜잭션이 없고, 취소 REQUESTED는 이미 커밋되어 다른 연결에서도 보인다")
  void noTransactionWhileCallingCardCompany() {
    AtomicBoolean transactionActive = new AtomicBoolean(true);
    AtomicReference<String> statusSeenByOtherConnection = new AtomicReference<>();
    doAnswer(invocation -> {
      String cancelTxnId = CANCEL_REQUEST.reader(invocation.getArgument(0)).getText(TXN_ID);

      transactionActive.set(TransactionSynchronizationManager.isActualTransactionActive());
      statusSeenByOtherConnection.set(cancelStatusFromNewConnection(cancelTxnId)); // 커밋 전이면 안 보인다
      return new Outcome.Received(cancelResponse(cancelTxnId, "0000", "30000002"));
    }).when(cardCompanyClient).send(any());

    cancel(approvedPayment(merchant));

    assertThat(transactionActive).isFalse();
    assertThat(statusSeenByOtherConnection).hasValue("REQUESTED");
  }

  @Test
  @DisplayName("U15 0420을 보낼 때 취소의 UNKNOWN은 이미 커밋되어 있다")
  void commitsUnknownBeforeNetCancel() {
    AtomicReference<String> statusDuringNetCancel = new AtomicReference<>();
    doAnswer(invocation -> {
      byte[] request = invocation.getArgument(0);
      if (msgTypeOf(request).equals("0420")) {
        String cancelTxnId = NET_CANCEL_REQUEST.reader(request).getText(ORIGINAL_TXN_ID);
        statusDuringNetCancel.set(cancelStatusFromNewConnection(cancelTxnId)); // 커밋 전이면 안 보인다
      }
      return new Outcome.Unknown(new SocketTimeoutException("Read timed out"));
    }).when(cardCompanyClient).send(any());

    cancel(approvedPayment(merchant));

    assertThat(statusDuringNetCancel).hasValue("UNKNOWN");
  }

  @Test
  @DisplayName("U16 결제를 CANCELLED로 바꾸지 못하면 취소의 CANCELLED도 롤백된다 (한 트랜잭션)")
  void rollsBackCancelWhenPaymentUpdateFails() {
    Payment payment = approvedPayment(merchant);
    cardCompanyAnswers(request -> {
      paymentMapper.cancel(payment.paymentId()); // 그사이 결제가 다른 경로로 바뀐 상황을 만든다
      return new Outcome.Received(cancelResponse(cancelTxnIdOf(request), "0000", "30000002"));
    });

    assertThatThrownBy(() -> cancel(payment)).isInstanceOf(IllegalStateException.class);
    assertThat(paymentCancelMapper.findLatestByPaymentId(payment.paymentId()))
      .map(PaymentCancel::status).hasValue(CancelStatus.REQUESTED);
  }

  @ParameterizedTest(name = "{0}을 보내는 사이")
  @ValueSource(strings = {"0400", "0420"})
  @DisplayName("U17 기록하려는 취소가 기대한 상태가 아니면 바꾸지 않고 멈춘다 (I3)")
  void stopsWhenCancelChangedElsewhere(String changedDuring) {
    Payment payment = approvedPayment(merchant);
    doAnswer(invocation -> {
      byte[] request = invocation.getArgument(0);
      if (msgTypeOf(request).equals(changedDuring)) { // 이 전문을 보내는 사이 취소가 다른 경로로 바뀐 상황을 만든다
        CancelStatus current = changedDuring.equals("0400") ? CancelStatus.REQUESTED : CancelStatus.UNKNOWN;
        // 0420도 공통부 거래고유번호가 원거래, 곧 이 취소의 번호다 (docs/02-message-spec.md)
        paymentCancelMapper.changeStatus(cancelTxnIdOf(request), current, CancelStatus.FAILED, "2001");
      }
      return msgTypeOf(request).equals("0420") ? netCancelled(request)
        : new Outcome.Unknown(new SocketTimeoutException("Read timed out"));
    }).when(cardCompanyClient).send(any());

    assertThatThrownBy(() -> cancel(payment)).isInstanceOf(IllegalStateException.class);
    ArgumentCaptor<byte[]> sent = ArgumentCaptor.forClass(byte[].class);
    verify(cardCompanyClient, atLeastOnce()).send(sent.capture());
    assertThat(msgTypeOf(sent.getValue())).isEqualTo(changedDuring); // 바뀐 것을 안 뒤로는 아무것도 보내지 않는다
  }

  @Test
  @DisplayName("U18 응답의 취소는 이번 요청이 보낸 취소다. 같은 결제에 더 나중 취소가 있어도 그렇다")
  void returnsOwnCancel() {
    Payment payment = approvedPayment(merchant);
    cardCompanyAnswers(request -> {
      // 실제로는 이번 취소가 FAILED로 끝난 직후 다른 요청이 새 취소를 저장할 때 생긴다
      paymentCancelMapper.insert(new PaymentCancel(null, payment.paymentId(), txnIdGenerator.next(), AMOUNT,
        CancelStatus.FAILED, "9999", null, null));
      return new Outcome.Received(cancelResponse(cancelTxnIdOf(request), "2001", null));
    });

    CancelOutcome outcome = cancel(payment);

    ArgumentCaptor<byte[]> sent = ArgumentCaptor.forClass(byte[].class);
    verify(cardCompanyClient).send(sent.capture());
    assertThat(outcome.cancel().cancelTxnId()).isEqualTo(cancelTxnIdOf(sent.getValue()));
    assertThat(outcome.cancel().resultCode()).isEqualTo("2001");
  }

  // ---------------------------------------------------------------- 도우미

  private CancelOutcome cancel(Payment payment) {
    return cancelService.cancel(merchant, payment.txnId(), AMOUNT);
  }

  private Merchant insertMerchant(MerchantStatus status) {
    String merchantNo = "S%09d".formatted(ThreadLocalRandom.current().nextInt(1_000_000_000));
    String apiKeyHash = HexFormat.of().formatHex(UUID.randomUUID().toString().getBytes())
      .substring(0, 64);
    merchantMapper.insert(new Merchant(null, merchantNo, "홍길동카페", 2,
      "004", "enc", "123-****-7890", "홍길동",
      status, apiKeyHash));
    return merchantMapper.findByMerchantNo(merchantNo).orElseThrow();
  }

  /**
   * 승인번호 30000001, 승인일시 2026-10-08 10:30:01로 승인된 결제
   */
  private Payment approvedPayment(Merchant owner) {
    Payment payment = paymentIn(owner, PaymentStatus.REQUESTED);
    paymentMapper.approve(payment.txnId(), "30000001", PAYMENT_APPROVED_AT, "0000");
    return paymentMapper.findByTxnId(payment.txnId()).orElseThrow();
  }

  /**
   * 승인을 거치지 않은 상태의 결제. 결과 코드는 이 테스트들과 상관없어 비워 둔다
   */
  private Payment paymentIn(PaymentStatus status) {
    return paymentIn(merchant, status);
  }

  private Payment paymentIn(Merchant owner, PaymentStatus status) {
    String txnId = txnIdGenerator.next();
    paymentMapper.insert(Payment.requested(txnId, owner.merchantId(), "key-" + txnId, "enc", "a".repeat(64),
      "411111******1111", 0, AMOUNT, PAYMENT_APPROVED_AT.minusSeconds(1)));
    if (status != PaymentStatus.REQUESTED) {
      paymentMapper.changeStatus(txnId, PaymentStatus.REQUESTED, status, null);
    }
    return paymentMapper.findByTxnId(txnId).orElseThrow();
  }

  /**
   * 커넥션 풀에서 새 연결을 따로 받아 조회한다. 서비스가 쓰는 연결과 다른 세션이다.
   */
  private String cancelStatusFromNewConnection(String cancelTxnId) throws SQLException {
    try (Connection connection = dataSource.getConnection();
         PreparedStatement statement = connection.prepareStatement(
           "SELECT status FROM payment_cancel WHERE cancel_txn_id = ?")) {
      statement.setString(1, cancelTxnId);
      try (ResultSet rs = statement.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  /**
   * 0400에는 받은 취소 번호를 그대로 돌려주는 0410으로 답한다.
   */
  private void respondWith(String responseCode, String approvalNo) {
    cardCompanyAnswers(request ->
      new Outcome.Received(cancelResponse(cancelTxnIdOf(request), responseCode, approvalNo))
    );
  }

  /**
   * 0400에는 {@code on0400}으로, 0420에는 0430 01(원거래 취소함)로 답한다. 테스트 중간에 다시 불러도 되도록
   * {@code doAnswer}로 바꾼다 ({@code when(mock.send(any()))}는 바꾸기 전 응답을 한 번 실행한다).
   */
  private void cardCompanyAnswers(Function<byte[], Outcome> on0400) {
    doAnswer(invocation -> {
      byte[] request = invocation.getArgument(0);
      return msgTypeOf(request).equals("0420") ? netCancelled(request) : on0400.apply(request);
    }).when(cardCompanyClient).send(any());
  }

  private static Outcome netCancelled(byte[] request) {
    String originalTxnId = NET_CANCEL_REQUEST.reader(request).getText(ORIGINAL_TXN_ID);
    return new Outcome.Received(NET_CANCEL_RESPONSE.writer()
      .set(MSG_TYPE, "0430")
      .set(TXN_ID, originalTxnId)
      .set(SENT_AT, "20261008150005")
      .set(RESPONSE_CODE, "0000")
      .set(ORIGINAL_TXN_ID, originalTxnId)
      .set(NET_CANCEL_RESULT, "01")
      .toBytes());
  }

  private static byte[] cancelResponse(String cancelTxnId, String responseCode, String approvalNo) {
    return CANCEL_RESPONSE.writer()
      .set(MSG_TYPE, "0410")
      .set(TXN_ID, cancelTxnId)
      .set(SENT_AT, "20261008150002")
      .set(RESPONSE_CODE, responseCode)
      .set(APPROVAL_NO, approvalNo)
      .set(APPROVED_AT, "20261008150002")
      .set(RESPONSE_MESSAGE, "정상")
      .toBytes();
  }

  private static String cancelTxnIdOf(byte[] request) {
    return CANCEL_REQUEST.reader(request).getText(TXN_ID);
  }

  /**
   * 전문은 모두 길이가 같고 공통부가 같아서, 어느 레이아웃으로 읽어도 전문구분코드는 같은 자리에 있다
   */
  private static String msgTypeOf(byte[] message) {
    return CANCEL_REQUEST.reader(message).getDigits(MSG_TYPE);
  }
}
