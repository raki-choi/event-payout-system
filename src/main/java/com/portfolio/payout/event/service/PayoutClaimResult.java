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
        Long payoutAmount
) {
    public enum Outcome {
        CLAIMED, EXISTING, OUTCOME_PENDING, COMPLETED
    }

    static PayoutClaimResult from(Outcome outcome, EventPayout payout) {
        return new PayoutClaimResult(outcome, payout.getPayoutId(), payout.getTranUuid(),
                payout.getPayoutStatus(), payout.getTranDate(), payout.getPayoutAmount());
    }

    static PayoutClaimResult pending(PayoutClaimAttempt attempt) {
        return new PayoutClaimResult(Outcome.OUTCOME_PENDING, null, attempt.candidateUuid(),
                null, attempt.businessTime().toLocalDate(), null);
    }
}
