package io.github.kkw855.settlement.simulator;

import io.github.kkw855.settlement.codec.Framing;
import io.github.kkw855.settlement.codec.MessageReader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.HexFormat;

import static io.github.kkw855.settlement.simulator.MessageLayouts.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 시뮬레이터 쪽 0100 레이아웃을 docs/02-message-spec.md 3장의 골든 샘플로 확인한다 (ADR-0002).
 *
 * <p>PG는 0100을 만드는 쪽이라 CardMessageLayoutsTest가 쓰기를 확인한다. 시뮬레이터는 받는 쪽이라 읽기를 확인한다.
 * 기대값은 명세 표를 한 줄씩 옮겨 만들고, 테스트 대상(MessageLayouts)을 쓰지 않는다.
 */
class GoldenSampleTest {

  /** 길이 접두 4바이트까지 포함한 154바이트 */
  private static final byte[] GOLDEN = concat(
    ascii("0150"),                                    // 길이 (프레이밍)
    ascii("0100"),                                    // 전문구분코드
    ascii("P2026100800000000001"),                    // 거래고유번호
    ascii("20261008103000"),                          // 전송일시
    ascii(" ".repeat(4)),                             // 응답코드 (요청은 공백)
    ascii(" ".repeat(8)),                             // 공통부 예비
    ascii("M000000001"),                              // 가맹점번호
    ascii("4111111111111111"),                        // 카드번호 (테스트 카드)
    ascii("2812"),                                    // 유효기간
    ascii("00"),                                      // 할부개월
    ascii("000000010000"),                            // 거래금액
    HexFormat.of().parseHex("C8ABB1E6B5BFC4ABC6E4"),  // 가맹점명: 홍길동카페 (10바이트)
    ascii(" ".repeat(30)),                            //    + 공백 30
    ascii(" ".repeat(16)));                           // 0100 예비

  @Test
  @DisplayName("G1 골든 샘플을 시뮬레이터의 0100 레이아웃으로 읽으면 명세 표의 값이 나온다")
  void readsGoldenSample() {
    MessageReader request = REQUEST_0100.reader(Arrays.copyOfRange(GOLDEN, 4, GOLDEN.length));

    assertThat(request.getDigits(MSG_TYPE)).isEqualTo("0100");
    assertThat(request.getText(TXN_ID)).isEqualTo("P2026100800000000001");
    assertThat(request.getDigits(SENT_AT)).isEqualTo("20261008103000");
    assertThat(request.getText(RESPONSE_CODE)).isEmpty();
    assertThat(request.getText(MERCHANT_NO)).isEqualTo("M000000001");
    assertThat(request.getDigits(CARD_NO)).isEqualTo("4111111111111111");
    assertThat(request.getDigits(EXPIRY)).isEqualTo("2812");
    assertThat(request.getDigits(INSTALLMENT)).isEqualTo("00");
    assertThat(request.getLong(AMOUNT)).isEqualTo(10_000L);
    assertThat(request.getText(MERCHANT_NAME)).isEqualTo("홍길동카페");
  }

  @Test
  @DisplayName("G2 골든 샘플 154바이트를 소켓에 그대로 쓰면 정상 승인(0110, 0000)이 돌아온다")
  void approvesGoldenSampleOverSocket() throws IOException {
    // 샘플의 유효기간(2812)이 지나도 깨지지 않게 시계를 샘플의 전송일시에 고정한다
    Clock clock = Clock.fixed(Instant.parse("2026-10-08T01:30:00Z"), ZoneId.of("Asia/Seoul"));
    try (SimulatorServer server = new SimulatorServer(0, new CardCompany(new ApprovalLedger(), clock, Duration.ZERO))) {
      server.start();
      try (Socket socket = new Socket("localhost", server.port())) {
        socket.setSoTimeout(1_000);
        socket.getOutputStream().write(GOLDEN); // 길이 접두까지 샘플 그대로 쓴다
        byte[] response = Framing.read(socket.getInputStream(), MESSAGE_LENGTH);

        // 응답도 시뮬레이터의 레이아웃이 아니라 명세의 공통부 오프셋으로 읽는다
        assertThat(ascii(response, 0, 4)).isEqualTo("0110");                   // 전문구분코드
        assertThat(ascii(response, 4, 20)).isEqualTo("P2026100800000000001");  // 거래고유번호
        assertThat(ascii(response, 38, 4)).isEqualTo("0000");                  // 응답코드
      }
    }
  }

  private static byte[] ascii(String s) {
    return s.getBytes(StandardCharsets.US_ASCII);
  }

  private static String ascii(byte[] bytes, int offset, int length) {
    return new String(bytes, offset, length, StandardCharsets.US_ASCII);
  }

  private static byte[] concat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] part : parts) {
      out.writeBytes(part);
    }
    return out.toByteArray();
  }
}
