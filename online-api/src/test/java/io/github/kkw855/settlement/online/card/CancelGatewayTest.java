package io.github.kkw855.settlement.online.card;

import io.github.kkw855.settlement.codec.MessageReader;
import io.github.kkw855.settlement.core.message.MessageLog;
import io.github.kkw855.settlement.core.message.MessageLogMapper;
import io.github.kkw855.settlement.online.card.CancelGateway.Result;
import io.github.kkw855.settlement.online.card.CardCompanyClient.Outcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.time.*;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static io.github.kkw855.settlement.online.card.CardMessageLayouts.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.Mockito.*;

/**
 * 0400을 바르게 만드는지, 0410을 언제 믿는지 확인한다.
 *
 * <p>DB 없이 돈다. 카드사 클라이언트는 Mockito로 바꾸고, 전문 로그는 메모리 목록에 모은다.
 * 취소·결제 상태까지 이어지는 흐름은 2-8c에서 실제 Oracle로 확인한다.
 */
class CancelGatewayTest {

  private static final String PAYMENT_TXN = "P2026112400000000001";
  private static final String CANCEL_TXN = "P2026112400000000002";
  private static final String OTHER_TXN = "P2026112400000000003";
  private static final Clock CLOCK = Clock.fixed( // 15:00:00 KST. 응답의 승인일시(15:00:01)와 일부러 다르게 둔다
    Instant.parse("2026-11-24T06:00:00Z"),
    ZoneId.of("Asia/Seoul")
  );
  private static final String APPROVED_AT_TEXT = "20261124150001";
  private static final LocalDateTime APPROVED_AT_VALUE = LocalDateTime.of(2026, 11, 24, 15, 0, 1);
  private static final CancelRequest REQUEST = new CancelRequest(CANCEL_TXN, PAYMENT_TXN, "30000001",
    LocalDate.of(2026, 11, 24), "M000000001", 10_000);

  private final CardCompanyClient client = mock(CardCompanyClient.class);
  private final MessageLogMapper messageLogMapper = mock(MessageLogMapper.class);
  private final List<MessageLog> logs = new ArrayList<>();
  private final CancelGateway gateway = new CancelGateway(client, new MessageLogger(messageLogMapper), CLOCK);

  @BeforeEach
  void collectLogs() {
    doAnswer(invocation -> logs.add(invocation.getArgument(0)))
      .when(messageLogMapper).insert(any());
  }

  @Test
  @DisplayName("X1 0400은 원거래를 승인번호·승인일자·가맹점번호까지 담아 가리킨다. 공통부의 거래고유번호" +
    "는 취소 자신의 번호다")
  void buildRequest() {
    when(client.send(any())).thenReturn(new Outcome.Received(response("0410", CANCEL_TXN, "0000",
      "30000002", APPROVED_AT_TEXT)));

    gateway.cancel(REQUEST);

    ArgumentCaptor<byte[]> sent = ArgumentCaptor.forClass(byte[].class);
    verify(client).send(sent.capture()); // 한 번만 보낸다
    MessageReader request = CANCEL_REQUEST.reader(sent.getValue());
    assertThat(request.getDigits(MSG_TYPE)).isEqualTo("0400");
    assertThat(request.getText(TXN_ID)).isEqualTo(CANCEL_TXN);
    assertThat(request.getDigits(SENT_AT)).isEqualTo("20261124150000");
    assertThat(request.getText(ORIGINAL_TXN_ID)).isEqualTo(PAYMENT_TXN);
    assertThat(request.getText(ORIGINAL_APPROVAL_NO)).isEqualTo("30000001");
    assertThat(request.getDigits(ORIGINAL_APPROVED_DATE)).isEqualTo("20261124");
    assertThat(request.getText(CANCEL_MERCHANT_NO)).isEqualTo("M000000001");
    assertThat(request.getLong(CANCEL_AMOUNT)).isEqualTo(10_000);
  }

  @Test
  @DisplayName("X2 0000이면 Cancelled. 취소 승인번호와 0410의 승인일시를 돌려주고, 로그는 취소 번호로 남는다")
  void cancelled() {
    when(client.send(any())).thenReturn(new Outcome.Received(response("0410", CANCEL_TXN, "0000",
      "30000002", APPROVED_AT_TEXT)));

    assertThat(gateway.cancel(REQUEST)).isEqualTo(new Result.Cancelled("30000002", APPROVED_AT_VALUE));
    assertThat(logs)
      .extracting(MessageLog::txnId, MessageLog::msgType, MessageLog::direction, MessageLog::responseCode)
      .containsExactly(
        tuple(CANCEL_TXN, "0400", "SEND", null),
        tuple(CANCEL_TXN, "0410", "RECV", "0000")
      );
  }

  @Test
  @DisplayName("X3 2002(이미 취소됨)이면 AlreadyCancelled. 승인번호가 비어 있어도 되고, 취소 일시는 " +
    "0410의 승인일시다")
  void alreadyCancelled() {
    when(client.send(any())).thenReturn(new Outcome.Received(response("0410", CANCEL_TXN, "2002",
      "", APPROVED_AT_TEXT)));

    assertThat(gateway.cancel(REQUEST)).isEqualTo(new Result.AlreadyCancelled(APPROVED_AT_VALUE));
  }

  @ParameterizedTest(name = "응답코드 {0}")
  @ValueSource(strings = {"2001", "9999"})
  @DisplayName("X4 그 밖의 응답코드는 Rejected. 카드사 응답코드를 그대로 돌려준다")
  void rejected(String responseCode) {
    when(client.send(any())).thenReturn(new Outcome.Received(response("0410", CANCEL_TXN, responseCode,
      "", APPROVED_AT_TEXT)));

    assertThat(gateway.cancel(REQUEST)).isEqualTo(new Result.Rejected(responseCode));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("notReceived")
  @DisplayName("X5 보내지 못하면 NotSent, 보낸 뒤 응답을 받지 못하면 Unknown. SEND 로그만 남는다")
  void withoutResponse(Outcome outcome, Class<? extends Result> expected) {
    when(client.send(any())).thenReturn(outcome);

    assertThat(gateway.cancel(REQUEST)).isInstanceOf(expected);
    assertThat(logs).extracting(MessageLog::direction).containsExactly("SEND");
  }

  static Stream<Arguments> notReceived() {
    return Stream.of(
      arguments(
        named("연결 실패 (NotSent)", new Outcome.NotSent(new ConnectException("Connection refused"))),
        Result.NotSent.class
      ),
      arguments(
        named("응답 시간 초과 (Unknown)", new Outcome.Unknown(new SocketTimeoutException("Read timed out"))),
        Result.Unknown.class
      )
    );
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("untrustedResponses")
  @DisplayName("X6 0410을 믿을 수 없으면 Unknown. 받은 전문은 RECV 로그로 남는다")
  void unknownWhenResponseIsUntrusted(byte[] response) {
    when(client.send(any())).thenReturn(new Outcome.Received(response));

    assertThat(gateway.cancel(REQUEST)).isInstanceOf(Result.Unknown.class);
    assertThat(logs)
      .extracting(MessageLog::direction)
      .containsExactly("SEND", "RECV");
  }

  /**
   * 정상 0410에서 값 하나씩만 바꾼다. 그래야 검사 하나가 빠졌을 때 그 줄이 실패한다.
   */
  static Stream<Named<byte[]>> untrustedResponses() {
    return Stream.of(
      named("전문구분코드가 0410이 아니다", response("0110", CANCEL_TXN, "0000",
        "30000002", APPROVED_AT_TEXT)),
      named("거래고유번호가 취소 번호와 다르다", response("0410", OTHER_TXN, "0000",
        "30000002", APPROVED_AT_TEXT)),
      named("응답코드가 숫자 4자리가 아니다", response("0410", CANCEL_TXN, "취소",
        "30000002", APPROVED_AT_TEXT)),
      named("0000인데 승인번호가 비어 있다", response("0410", CANCEL_TXN, "0000",
        "", APPROVED_AT_TEXT)),
      named("0000인데 승인일시가 날짜가 아니다", response("0410", CANCEL_TXN, "0000",
        "30000002", "20261399000000")),
      named("2002인데 승인일시가 날짜가 아니다", response("0410", CANCEL_TXN, "2002",
        "", "20261399000000"))
    );
  }

  private static byte[] response(String msgType, String txnId, String responseCode, String approvalNo, String approvedAt) {
    return CANCEL_RESPONSE.writer()
      .set(MSG_TYPE, msgType)
      .set(TXN_ID, txnId)
      .set(SENT_AT, APPROVED_AT_TEXT)
      .set(RESPONSE_CODE, responseCode)
      .set(APPROVAL_NO, approvalNo)
      .set(APPROVED_AT, approvedAt)
      .set(RESPONSE_MESSAGE, "정상")
      .toBytes();
  }
}
