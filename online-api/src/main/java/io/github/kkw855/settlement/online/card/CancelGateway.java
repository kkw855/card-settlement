package io.github.kkw855.settlement.online.card;

import io.github.kkw855.settlement.codec.CodecException;
import io.github.kkw855.settlement.codec.MessageReader;
import io.github.kkw855.settlement.online.card.CardCompanyClient.Outcome;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

import static io.github.kkw855.settlement.online.card.CardMessageLayouts.*;

/**
 * 0400 취소 요청을 만들어 보내고, 0410 응답을 해석한다 (docs/02-message-spec.md 1·3장).
 *
 * <p>0410은 0110과 같은 규칙으로 확인한다. 전문구분코드가 0410이 아니거나, 거래고유번호가 보낸 취소 번호와
 * 다르거나, 형식이 틀리면 카드사가 취소했는지 알 수 없다. 이때는 {@link Result.Unknown}이고, 부르는 쪽이
 * 취소를 망취소로 되돌린다.
 */
public final class CancelGateway {

  public sealed interface Result {

    /** 카드사가 취소했다 (0000). 취소 승인번호를 새로 받았다. */
    record Cancelled(String approvalNo, LocalDateTime cancelledAt) implements Result {}

    /** 카드사에서 이미 취소된 거래다 (2002). 카드사 쪽 상태에 맞춰 취소된 것으로 본다. 승인번호는 새로 나오지 않는다. */
    record AlreadyCancelled(LocalDateTime cancelledAt) implements Result {}

    /** 카드사가 취소를 받아들이지 않았다 (2001 원거래 없음, 9999 등). 결제는 승인 상태 그대로다. */
    record Rejected(String responseCode) implements Result {}

    /** 연결이 안 돼서 보내지 못했다. 카드사 쪽에는 이 취소가 없다. */
    record NotSent() implements Result {}

    /** 보냈지만 결과를 확인하지 못했다. 원전문구분코드 0400으로 망취소해야 한다. */
    record Unknown(String reason) implements Result {}
  }

  private static final DateTimeFormatter DATE = DateTimeFormatter.BASIC_ISO_DATE; // yyyyMMdd

  private final CardCompanyClient client;
  private final MessageLogger messageLogger;
  private final Clock clock;

  public CancelGateway(CardCompanyClient client, MessageLogger messageLogger, Clock clock) {
    this.client = client;
    this.messageLogger = messageLogger;
    this.clock = clock;
  }

  public Result cancel(CancelRequest request) {
    byte[] message = CANCEL_REQUEST.writer()
      .set(MSG_TYPE, "0400")
      .set(TXN_ID, request.cancelTxnId())
      .set(SENT_AT, LocalDateTime.now(clock).format(TIMESTAMP))
      .set(ORIGINAL_TXN_ID, request.originalTxnId())
      .set(ORIGINAL_APPROVAL_NO, request.originalApprovalNo())
      .set(ORIGINAL_APPROVED_DATE, request.originalApprovedDate().format(DATE))
      .set(CANCEL_MERCHANT_NO, request.merchantNo())
      .set(CANCEL_AMOUNT, request.amount())
      .toBytes();

    messageLogger.sent(request.cancelTxnId(), "0400", message);

    long start = System.nanoTime();
    Outcome outcome = client.send(message);
    long elapsedMs = (System.nanoTime() - start) / 1_000_000;

    return switch (outcome) {
      //noinspection unused
      case Outcome.NotSent(Exception cause) -> new Result.NotSent();
      case Outcome.Unknown(Exception cause) -> new Result.Unknown(cause.getClass().getSimpleName());
      case Outcome.Received(byte[] response) -> interpret(request.cancelTxnId(), response, elapsedMs);
    };
  }

  private Result interpret(String cancelTxnId, byte[] response, long elapsedMs) {
    try {
      MessageReader reader = CANCEL_RESPONSE.reader(response);
      String responseCode = reader.getText(RESPONSE_CODE);

      messageLogger.received(cancelTxnId, reader.getDigits(MSG_TYPE), response, responseCode, elapsedMs);

      if (!"0410".equals(reader.getDigits(MSG_TYPE)) || !cancelTxnId.equals(reader.getText(TXN_ID))) {
        return new Result.Unknown("응답 전문이 요청과 맞지 않는다");
      }
      if (!CardMessageLayouts.isResponseCode(responseCode)) {
        return new Result.Unknown("응답 코드 형식이 틀렸다");
      }

      return switch (responseCode) {
        case "0000" -> {
          String approvalNo = reader.getText(APPROVAL_NO);
          if (!CardMessageLayouts.isApprovalNo(approvalNo)) {
            yield new Result.Unknown("승인번호 형식이 틀렸다"); // 카드사에는 취소가 남아 있다. 기록할 수 없으니 망취소로 되돌린다
          }

          yield new Result.Cancelled(approvalNo, cancelledAt(reader));
        }
        case "2002" -> new Result.AlreadyCancelled(cancelledAt(reader));
        default -> new Result.Rejected(responseCode);
      };
    } catch (CodecException | DateTimeParseException e) {
      return new Result.Unknown("응답 전문을 해석할 수 없다: " + e.getClass().getSimpleName());
    }
  }

  /**
   * 취소 일시는 PG 시계가 아니라 0410의 승인일시다. 매입 파일을 만드는 카드사와 같은 시계를 써야
   * 자정 근처의 취소가 대사에서 어긋나지 않는다 (docs/04-batch.md 2장).
   */
  private static LocalDateTime cancelledAt(MessageReader reader) {
    return LocalDateTime.parse(reader.getDigits(APPROVED_AT), TIMESTAMP);
  }
}
