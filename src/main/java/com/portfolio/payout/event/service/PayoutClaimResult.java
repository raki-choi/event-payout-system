package com.portfolio.payout.event.service;

import com.portfolio.payout.event.domain.EventPayout;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;

/** 선점·조회 결과와 고객 요청에 연결된 별도 TX4 결과를 전달한다. */
public record PayoutClaimResult(
        Outcome outcome,
        Long payoutId,
        UUID tranUuid,
        String payoutStatus,
        LocalDate tranDate,
        Long payoutAmount,
        Integer attemptNo,
        LocalDateTime processingStartedDatetime,
        PayoutReconciliationResult reconciliation
) {
    public enum Outcome {
        CLAIMED, EXISTING, OUTCOME_PENDING, COMPLETED
    }

    /** 최초 시도를 선점하거나 완료한 결과에 시도번호 1을 지정한다. 그 밖의 결과는 시도번호를 미확인 상태로 둔다. */
    public PayoutClaimResult(Outcome outcome, Long payoutId, UUID tranUuid, String payoutStatus,
                             LocalDate tranDate, Long payoutAmount) {
        this(outcome, payoutId, tranUuid, payoutStatus, tranDate, payoutAmount,
                outcome == Outcome.CLAIMED || outcome == Outcome.COMPLETED ? 1 : null);
    }

    /** 지급 시도번호가 알려진 결과를 시작 시각과 대사 판정 없이 구성한다. */
    public PayoutClaimResult(Outcome outcome, Long payoutId, UUID tranUuid, String payoutStatus,
                             LocalDate tranDate, Long payoutAmount, Integer attemptNo) {
        this(outcome, payoutId, tranUuid, payoutStatus, tranDate, payoutAmount, attemptNo, null, null);
    }

    /** 시도번호를 별도로 검증하지 않은 마스터 스냅샷을 결과에 담는다. 최초 선점과 완료에는 번호 1을 사용한다. */
    static PayoutClaimResult from(Outcome outcome, EventPayout payout) {
        Integer attemptNo = outcome == Outcome.CLAIMED || outcome == Outcome.COMPLETED ? 1 : null;
        return from(outcome, payout, attemptNo);
    }

    /** 마스터의 현재 값과 호출자가 확인한 시도번호를 결과에 담는다. */
    static PayoutClaimResult from(Outcome outcome, EventPayout payout, Integer attemptNo) {
        return new PayoutClaimResult(outcome, payout.getPayoutId(), payout.getTranUuid(),
                payout.getPayoutStatus(), payout.getTranDate(), payout.getPayoutAmount(), attemptNo,
                payout.getProcessingStartedDatetime(), null);
    }

    /** 잠금 전 조회 스냅샷을 보존하면서 잠금 후 판정과 지급 상태를 별도의 대사 결과로 담는다. */
    PayoutClaimResult withReconciliation(PayoutReconciliationResult result) {
        return new PayoutClaimResult(outcome, payoutId, tranUuid, payoutStatus, tranDate, payoutAmount, attemptNo,
                processingStartedDatetime, result);
    }

    /** 최초 선점의 저장을 확인하지 못한 경우 후보 UUID와 최초 업무일만 포함해 결과를 보류한다. */
    static PayoutClaimResult pending(PayoutClaimAttempt attempt) {
        return new PayoutClaimResult(Outcome.OUTCOME_PENDING, null, attempt.candidateUuid(),
                null, attempt.businessTime().toLocalDate(), null);
    }

    /** 재거래의 저장을 확인하지 못한 경우 기존 지급 ID, 후보 UUID, 시도번호를 포함해 결과를 보류한다. */
    static PayoutClaimResult pendingRetry(long payoutId, PayoutClaimWrite write) {
        return new PayoutClaimResult(Outcome.OUTCOME_PENDING, payoutId, write.candidateUuid(),
                null, null, null, write.attemptNo());
    }
}
