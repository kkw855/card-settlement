package io.github.kkw855.settlement.simulator;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;

/**
 * 가상 카드사를 띄우고 끄는 입구. {@link SimulatorApplication}과 PG(online-api)의 E2E 테스트가 쓴다.
 *
 * <p>이 클래스만 패키지 밖에 연다. 서버, 업무 로직, 원장, 전문 정의는 그대로 감춘다.
 * PG가 시뮬레이터의 전문 정의를 가져다 쓰지 못하게 하기 위해서다 (ADR-0002).
 */
public final class Simulator implements AutoCloseable {

  private final SimulatorServer server;

  private Simulator(SimulatorServer server) {
    this.server = server;
  }

  /**
   * @param port 0이면 비어 있는 포트를 OS가 고른다. 고른 포트는 {@link #port()}로 얻는다.
   * @param responseDelay 지연 시나리오(끝자리 009·109·119)에서 응답을 늦출 시간. PG의 응답 대기보다 길어야 한다.
   */
  public static Simulator start(int port, Duration responseDelay) throws IOException {
    Clock clock = Clock.system(ZoneId.of("Asia/Seoul"));
    SimulatorServer server = new SimulatorServer(port, new CardCompany(new ApprovalLedger(), clock, responseDelay));
    server.start();
    return new Simulator(server);
  }

  public int port() {
    return server.port();
  }

  /** 원장은 메모리에만 있어서, 끄면 승인 기록도 사라진다. */
  @Override
  public void close() throws IOException {
    server.close();
  }
}
