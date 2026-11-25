package com.portfolio.payout.event.service;

import com.portfolio.payout.event.domain.EventPayout;

import java.time.LocalDate;
import java.util.UUID;

public record PayoutClaimResult(
        Outcome outcome,
        Long payoutId,
        UUID tranUuid,
        String payoutStatus,
        LocalDate tranDate,
        Long payoutAmount,
        Integer attemptNo
) {
    public enum Outcome {
        CLAIMED, EXISTING, OUTCOME_PENDING, COMPLETED
    }

    public PayoutClaimResult(Outcome outcome, Long payoutId, UUID tranUuid, String payoutStatus,
                             LocalDate tranDate, Long payoutAmount) {
        this(outcome, payoutId, tranUuid, payoutStatus, tranDate, payoutAmount,
                outcome == Outcome.CLAIMED || outcome == Outcome.COMPLETED ? 1 : null);
    }

    static PayoutClaimResult from(Outcome outcome, EventPayout payout) {
        return new PayoutClaimResult(outcome, payout.getPayoutId(), payout.getTranUuid(),
                payout.getPayoutStatus(), payout.getTranDate(), payout.getPayoutAmount());
    }

    static PayoutClaimResult from(Outcome outcome, EventPayout payout, int attemptNo) {
        return new PayoutClaimResult(outcome, payout.getPayoutId(), payout.getTranUuid(),
                payout.getPayoutStatus(), payout.getTranDate(), payout.getPayoutAmount(), attemptNo);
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
