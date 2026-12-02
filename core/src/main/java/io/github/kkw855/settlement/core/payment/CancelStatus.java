package io.github.kkw855.settlement.core.payment;

/** 취소 상태 (docs/00-domain.md 4장). DB에는 이름 그대로 저장한다. */
public enum CancelStatus {
  REQUESTED,
  CANCELLED,
  FAILED,
  UNKNOWN,
  NET_CANCELLED
}
