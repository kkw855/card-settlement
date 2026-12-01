package io.github.kkw855.settlement.online.card;

import java.time.LocalDate;

/**
 * 0400에 담을 값. 카드사는 원거래고유번호로 승인을 찾고, 원승인번호·원승인일자·가맹점번호까지 모두 맞아야
 * 같은 거래로 본다. 하나라도 다르면 2001(원거래 없음)이다 (docs/02-message-spec.md 4장).
 *
 * @param cancelTxnId 취소의 거래고유번호. 취소도 자기 번호를 따로 받는다 (docs/00-domain.md 2장)
 * @param originalApprovedDate 원승인일자. 결제의 승인일시(0110의 승인일시)에서 날짜만 쓴다
 * @param amount 취소 금액. v1은 원거래 금액과 같다
 */
public record CancelRequest(String cancelTxnId, String originalTxnId, String originalApprovalNo,
                            LocalDate originalApprovedDate, String merchantNo, long amount) {}
