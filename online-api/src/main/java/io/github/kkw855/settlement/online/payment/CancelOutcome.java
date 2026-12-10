package io.github.kkw855.settlement.online.payment;

import io.github.kkw855.settlement.core.payment.Payment;
import io.github.kkw855.settlement.core.payment.PaymentCancel;

/**
 * 취소 요청의 결과. 이번에 카드사까지 다녀왔든, 이미 취소된 결제라 보내지 않았든 HTTP 200이다
 * (docs/api/openapi.yaml의 cancelPayment).
 *
 * @param cancel 이번 요청이 만든 취소. 이미 취소된 결제라 보내지 않았으면 그 결제를 취소한 취소다
 */
public record CancelOutcome(Payment payment, PaymentCancel cancel) {}
