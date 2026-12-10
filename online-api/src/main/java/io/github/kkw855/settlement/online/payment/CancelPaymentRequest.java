package io.github.kkw855.settlement.online.payment;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * POST /v1/payments/{txnId}/cancel 본문 (docs/api/openapi.yaml의 CancelRequest).
 *
 * <p>금액을 {@code Long} + {@code @NotNull}로 받는 이유는 {@link ApprovePaymentRequest}와 같다.
 * 상한은 두지 않는다. v1은 결제 금액과 같아야 하므로 큰 값은 어차피 422다.
 */
public record CancelPaymentRequest(
  @NotNull(message = "필수다")
  @Min(value = 1, message = "1원 이상이어야 한다")
  Long amount
) {}
