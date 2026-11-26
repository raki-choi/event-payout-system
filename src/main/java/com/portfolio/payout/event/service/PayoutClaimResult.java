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

    public PayoutClaimResult(Outcome outcome, Long payoutId, UUID tranUuid, String payoutStatus,
                             LocalDate tranDate, Long payoutAmount) {
        this(outcome, payoutId, tranUuid, payoutStatus, tranDate, payoutAmount,
                outcome == Outcome.CLAIMED || outcome == Outcome.COMPLETED ? 1 : null);
    }

    public PayoutClaimResult(Outcome outcome, Long payoutId, UUID tranUuid, String payoutStatus,
                             LocalDate tranDate, Long payoutAmount, Integer attemptNo) {
        this(outcome, payoutId, tranUuid, payoutStatus, tranDate, payoutAmount, attemptNo, null, null);
    }

    static PayoutClaimResult from(Outcome outcome, EventPayout payout) {
        Integer attemptNo = outcome == Outcome.CLAIMED || outcome == Outcome.COMPLETED ? 1 : null;
        return from(outcome, payout, attemptNo);
    }

    static PayoutClaimResult from(Outcome outcome, EventPayout payout, Integer attemptNo) {
        return new PayoutClaimResult(outcome, payout.getPayoutId(), payout.getTranUuid(),
                payout.getPayoutStatus(), payout.getTranDate(), payout.getPayoutAmount(), attemptNo,
                payout.getProcessingStartedDatetime(), null);
    }

    /** 기존 조회 필드는 잠금 전 스냅샷이며, 잠금 후 판정과 상태는 reconciliation에 있다. */
    PayoutClaimResult withReconciliation(PayoutReconciliationResult result) {
        return new PayoutClaimResult(outcome, payoutId, tranUuid, payoutStatus, tranDate, payoutAmount, attemptNo,
                processingStartedDatetime, result);
    }

    static PayoutClaimResult pending(PayoutClaimAttempt attempt) {
        return new PayoutClaimResult(Outcome.OUTCOME_PENDING, null, attempt.candidateUuid(),
                null, attempt.businessTime().toLocalDate(), null);
    }

    static PayoutClaimResult pendingRetry(long payoutId, PayoutClaimWrite write) {
        return new PayoutClaimResult(Outcome.OUTCOME_PENDING, payoutId, write.candidateUuid(),
                null, null, null, write.attemptNo());
    }
}
