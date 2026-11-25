package com.portfolio.payout.event.service;

import org.hibernate.exception.ConstraintViolationException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;

@Service
public class EventPayoutService {

    private static final String BUSINESS_KEY_CONSTRAINT = "uk_events_payouts_01";
    private static final int MYSQL_DUPLICATE_KEY = 1062;

    private final PayoutClaimService claims;
    private final PayoutExecutionService execution;
    private final PayoutFailureService failureRecorder;
    private final Clock clock;
    private final long dailyProductId;

    EventPayoutService(PayoutClaimService claims, PayoutExecutionService execution,
                       PayoutFailureService failureRecorder, Clock clock,
                       @Value("${event-payout.daily-product-id}") long dailyProductId) {
        this.claims = claims;
        this.execution = execution;
        this.failureRecorder = failureRecorder;
        this.clock = clock;
        this.dailyProductId = dailyProductId;
    }

    /** Called by an internal caller supplying a verified customer identity. */
    @Transactional(propagation = Propagation.NEVER)
    public PayoutClaimResult requestCheckIn(String customerNo) {
        if (customerNo == null || customerNo.isBlank() || customerNo.length() > 20) {
            throw new IllegalArgumentException("검증된 고객번호가 필요합니다.");
        }
        if (dailyProductId <= 0) {
            throw new IllegalStateException("일일 지급 상품이 설정되지 않았습니다.");
        }
        var attempt = new PayoutClaimAttempt(customerNo, dailyProductId, clock.instant());
        PayoutClaimResult claim = claimPayout(attempt);
        if (claim.outcome() != PayoutClaimResult.Outcome.CLAIMED) {
            return claim;
        }

        var observation = new PayoutExecutionService.CompletionObservation();
        try {
            return execution.execute(claim, observation);
        } catch (RuntimeException failure) {
            var executionFailure = PayoutExecutionException.from(claim, observation, failure);
            if (executionFailure.getOutcome() == PayoutExecutionException.Outcome.ROLLED_BACK) {
                recordFailure(executionFailure);
            }
            throw executionFailure;
        }
    }

    private void recordFailure(PayoutExecutionException executionFailure) {
        var observation = new PayoutFailureService.CompletionObservation();
        try {
            var outcome = failureRecorder.hasPaymentEvidence(executionFailure.getTranUuid())
                    ? PayoutExecutionException.FailureRecordOutcome.REJECTED
                    : failureRecorder.recordFailure(executionFailure, observation);
            executionFailure.reportFailureRecordOutcome(outcome);
        } catch (RuntimeException recordingFailure) {
            var outcome = observation.outcomeUnknown()
                    ? PayoutExecutionException.FailureRecordOutcome.OUTCOME_UNKNOWN
                    : PayoutExecutionException.FailureRecordOutcome.UNAVAILABLE;
            executionFailure.reportFailureRecordOutcome(outcome);
            executionFailure.addSuppressed(recordingFailure);
        }
    }

    private PayoutClaimResult claimPayout(PayoutClaimAttempt attempt) {
        try {
            return claims.claim(attempt);
        } catch (RuntimeException failure) {
            boolean duplicate = attempt.rolledBackBeforeCommit() && isBusinessKeyConflict(failure);
            if (attempt.candidateUuid() == null || (attempt.rolledBackBeforeCommit() && !duplicate)) {
                throw failure;
            }
            try {
                return claims.findRecordedClaim(attempt, duplicate);
            } catch (DataAccessException | TransactionException unavailable) {
                return PayoutClaimResult.pending(attempt);
            }
        }
    }

    private boolean isBusinessKeyConflict(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConstraintViolationException violation
                    && violation.getErrorCode() == MYSQL_DUPLICATE_KEY) {
                String name = violation.getConstraintName();
                return BUSINESS_KEY_CONSTRAINT.equals(name)
                        || ("events_payouts." + BUSINESS_KEY_CONSTRAINT).equals(name);
            }
        }
        return false;
    }
}
