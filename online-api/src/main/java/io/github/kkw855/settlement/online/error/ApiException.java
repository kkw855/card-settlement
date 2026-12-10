package io.github.kkw855.settlement.online.error;

import java.util.Map;

/**
 * 요청을 처리하지 않고 오류 응답으로 돌려보낸다. 응답 형식은 {@link ApiExceptionHandler}가 만든다.
 *
 * <p>메시지(응답의 {@code detail})와 확장 필드는 가맹점에게 그대로 보인다. 카드 정보를 넣지 않는다 (I10)
 */
public final class ApiException extends RuntimeException {

  private final ErrorCode code;
  private final Map<String, Object> properties;

  public ApiException(ErrorCode code, String message) {
    this(code, message, Map.of());
  }

  /**
   * @param properties 응답에 더할 필드 (RFC 9457의 확장 멤버). 예: NOT_CANCELLABLE의 {@code currentStatus}.
   *                   {@code code}·{@code status} 같은 기존 필드 이름은 쓰지 않는다
   */
  public ApiException(ErrorCode code, String message, Map<String, Object> properties) {
    super(message);
    this.code = code;
    this.properties = Map.copyOf(properties);
  }

  public ErrorCode code() {
    return code;
  }

  public Map<String, Object> properties() {
    return properties;
  }
}
