package io.github.kkw855.settlement.online;

import io.github.kkw855.settlement.core.merchant.ApiKeys;
import io.github.kkw855.settlement.core.merchant.Merchant;
import io.github.kkw855.settlement.core.merchant.MerchantMapper;
import io.github.kkw855.settlement.core.merchant.MerchantStatus;
import io.github.kkw855.settlement.core.message.MessageLogMapper;
import io.github.kkw855.settlement.simulator.Simulator;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.*;

/**
 * PG를 실제 시뮬레이터에 붙여 금액 끝자리 시나리오를 확인한다 (docs/02-message-spec.md 4장).
 *
 * <p>다른 통합 테스트는 CardCompanyClient를 가짜로 바꾼다. 여기서만 PG와 시뮬레이터가 각자 정의한 전문(ADR-0002)을
 * 실제 TCP로 주고받는다. 0100·0110, 0400·0410, 0420·0430이 모두 지나간다.
 *
 * <ul>
 *   <li>시뮬레이터는 같은 JVM 안에 띄우고, OS가 고른 포트를 PG 설정에 넘긴다.
 *   <li>빨리 끝나도록 PG의 응답 대기를 1초, 시뮬레이터의 응답 지연을 2초로 줄였다. 운영(3초, 5초)처럼 지연이 대기보다 길다.
 *   <li>망취소 재시도 대기는 {@link IntegrationTest}가 0초로 둔다. 횟수(최초 1회 + 재시도 3회)는 운영과 같다.
 * </ul>
 */
@AutoConfigureMockMvc
class SimulatorE2ETest extends IntegrationTest {

  private static final Duration SIMULATOR_DELAY = Duration.ofSeconds(2); // PG 응답 대기(1초)보다 길게
  private static final String CARD_NUMBER = "4111111111111111"; // 테스트 카드
  /** 시뮬레이터는 실제 시계로 유효기간을 본다. 해가 바뀌어도 깨지지 않게 먼 미래로 둔다. */
  private static final String CARD_EXPIRY = "4912";

  private static final Simulator SIMULATOR;

  static {
    try {
      SIMULATOR = Simulator.start(0, SIMULATOR_DELAY); // 포트는 OS가 고른다
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @DynamicPropertySource
  static void cardCompany(DynamicPropertyRegistry registry) {
    registry.add("card-company.host", () -> "localhost"); // 시뮬레이터는 루프백에만 연다. 환경 변수 CARD_COMPANY_HOST를 무시한다
    registry.add("card-company.port", SIMULATOR::port);
    registry.add("card-company.read-timeout", () -> "1s");
  }

  @AfterAll
  static void stopSimulator() throws IOException {
    SIMULATOR.close();
  }

  @Autowired
  MockMvcTester mvc;
  @Autowired
  MerchantMapper merchantMapper;
  @Autowired
  MessageLogMapper messageLogMapper;

  /** 테스트마다 새 가맹점의 API 키 */
  String apiKey;

  @BeforeEach
  void newMerchant() {
    apiKey = "test-" + UUID.randomUUID();
    String merchantNo = "E%09d".formatted(ThreadLocalRandom.current().nextInt(1_000_000_000));
    merchantMapper.insert(new Merchant(null, merchantNo, "홍길동카페", 2,
      "004", "enc", "123-****-7890", "홍길동", MerchantStatus.ACTIVE, ApiKeys.hash(apiKey)));
  }

  @Test
  @DisplayName("E1 정상 승인: APPROVED(0000), 승인번호와 승인일시(KST)는 시뮬레이터가 정한다")
  void approves() {
    MvcTestResult result = approve(CARD_NUMBER, 10_000);

    assertThat(result).hasStatus(HttpStatus.CREATED)
      .bodyJson()
      .hasPathSatisfying("$.status", value -> assertThat(value).isEqualTo("APPROVED"))
      .hasPathSatisfying("$.result.code", value -> assertThat(value).isEqualTo("0000"))
      .hasPathSatisfying("$.approvalNo", value -> assertThat(value).asString().matches("\\d{8}"));
    // 승인일시는 시뮬레이터의 시계에서 온다. 시계가 KST가 아니면 지금과 몇 시간씩 벌어진다
    OffsetDateTime approvedAt = OffsetDateTime.parse(
      assertThat(result).bodyJson().extractingPath("$.approvedAt").asString().actual());
    assertThat(approvedAt).isCloseTo(OffsetDateTime.now(), within(1, ChronoUnit.MINUTES));
    assertThat(logsOf(txnIdOf(result))).containsExactly(
      tuple("0100", "SEND", null), tuple("0110", "RECV", "0000"));
  }

  @Test
  @DisplayName("E2 끝자리 001: 카드사가 거절해 DECLINED(1001)")
  void declines() {
    MvcTestResult result = approve(CARD_NUMBER, 10_001);

    assertThat(result).hasStatus(HttpStatus.CREATED)
      .bodyJson()
      .hasPathSatisfying("$.status", value -> assertThat(value).isEqualTo("DECLINED"))
      .hasPathSatisfying("$.result.code", value -> assertThat(value).isEqualTo("1001"));
    assertThat(logsOf(txnIdOf(result))).containsExactly(
      tuple("0100", "SEND", null), tuple("0110", "RECV", "1001"));
  }

  /** PG는 카드번호의 형식(숫자 16자리)만 본다. Luhn은 카드사가 검사한다 (docs/03-api.md 8장). */
  @Test
  @DisplayName("E3 Luhn 검증에 실패하는 카드번호: 카드사가 거절해 DECLINED(1003)")
  void declinesInvalidCardNumber() {
    MvcTestResult result = approve("4111111111111112", 10_000); // 마지막 자리 오타

    assertThat(result).hasStatus(HttpStatus.CREATED)
      .bodyJson()
      .hasPathSatisfying("$.status", value -> assertThat(value).isEqualTo("DECLINED"))
      .hasPathSatisfying("$.result.code", value -> assertThat(value).isEqualTo("1003"));
    assertThat(logsOf(txnIdOf(result))).containsExactly(
      tuple("0100", "SEND", null), tuple("0110", "RECV", "1003"));
  }

  /** 109는 카드사가 실제로는 취소하지 않는다. PG는 009와 구별할 수 없고, 다음 날 대사(Phase 3)가 잡는다. */
  @ParameterizedTest(name = "{0}원")
  @ValueSource(longs = {10_009, 10_109})
  @DisplayName("E4 끝자리 009·109: 응답이 늦어 망취소하고, 0430(01)을 받아 NET_CANCELLED(P002)")
  void netCancelsDelayedApproval(long amount) {
    MvcTestResult result = approve(CARD_NUMBER, amount);

    assertThat(result).hasStatus(HttpStatus.CREATED)
      .bodyJson()
      .hasPathSatisfying("$.status", value -> assertThat(value).isEqualTo("NET_CANCELLED"))
      .hasPathSatisfying("$.result.code", value -> assertThat(value).isEqualTo("P002"));
    assertThat(logsOf(txnIdOf(result))).containsExactly(
      tuple("0100", "SEND", null), tuple("0420", "SEND", null), tuple("0430", "RECV", "0000"));
  }

  @Test
  @DisplayName("E5 끝자리 119: 망취소에 응답이 없어 4번 보내고 UNKNOWN(P003)")
  void staysUnknownWhenNetCancelIsIgnored() {
    MvcTestResult result = approve(CARD_NUMBER, 10_119);

    assertThat(result).hasStatus(HttpStatus.CREATED)
      .bodyJson()
      .hasPathSatisfying("$.status", value -> assertThat(value).isEqualTo("UNKNOWN"))
      .hasPathSatisfying("$.result.code", value -> assertThat(value).isEqualTo("P003"));
    assertThat(logsOf(txnIdOf(result))).containsExactly(
      tuple("0100", "SEND", null),
      tuple("0420", "SEND", null), tuple("0420", "SEND", null), tuple("0420", "SEND", null), tuple("0420", "SEND", null));
  }

  @Test
  @DisplayName("E6 취소: 승인한 결제를 취소하면 결제·취소 모두 CANCELLED(0000), 취소 승인번호는 시뮬레이터가 발급한다")
  void cancels() {
    String txnId = txnIdOf(approve(CARD_NUMBER, 10_000));

    MvcTestResult result = mvc.post().uri("/v1/payments/" + txnId + "/cancel")
      .header("X-Api-Key", apiKey)
      .contentType(MediaType.APPLICATION_JSON)
      .content("""
        {"amount":10000}
        """)
      .exchange();

    assertThat(result).hasStatus(HttpStatus.OK)
      .bodyJson()
      .hasPathSatisfying("$.status", value -> assertThat(value).isEqualTo("CANCELLED"))
      .hasPathSatisfying("$.cancel.status", value -> assertThat(value).isEqualTo("CANCELLED"))
      .hasPathSatisfying("$.cancel.result.code", value -> assertThat(value).isEqualTo("0000"))
      .hasPathSatisfying("$.cancel.approvalNo", value -> assertThat(value).asString().matches("\\d{8}"));
    String cancelTxnId = assertThat(result).bodyJson().extractingPath("$.cancel.cancelTxnId").asString().actual();
    assertThat(logsOf(cancelTxnId)).containsExactly(
      tuple("0400", "SEND", null), tuple("0410", "RECV", "0000"));
  }

  private MvcTestResult approve(String cardNumber, long amount) {
    return mvc.post().uri("/v1/payments")
      .header("X-Api-Key", apiKey)
      .header("Idempotency-Key", UUID.randomUUID().toString())
      .contentType(MediaType.APPLICATION_JSON)
      .content("""
        {"cardNumber":"%s","cardExpiry":"%s","installmentMonths":0,"amount":%d}
        """.formatted(cardNumber, CARD_EXPIRY, amount))
      .exchange();
  }

  private static String txnIdOf(MvcTestResult result) {
    return assertThat(result).bodyJson().extractingPath("$.txnId").asString().actual();
  }

  /** 거래고유번호의 전문 로그를 (전문구분코드, 방향, 응답코드)로 남긴 순서대로 꺼낸다 */
  private List<Tuple> logsOf(String txnId) {
    return messageLogMapper.findByTxnId(txnId).stream()
      .map(log -> tuple(log.msgType(), log.direction(), log.responseCode()))
      .toList();
  }
}
