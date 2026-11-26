package com.portfolio.payout.event.service;

import org.hibernate.exception.ConstraintViolationException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

@Service
public class EventPayoutService {

    private static final String BUSINESS_KEY_CONSTRAINT = "uk_events_payouts_01";
    private static final int MYSQL_DUPLICATE_KEY = 1062;

    private final PayoutClaimService claims;
    private final PayoutRetryClaimService retryClaims;
    private final PayoutExecutionService execution;
    private final PayoutFailureService failureRecorder;
    private final PayoutReconciliationService reconciliation;
    private final Clock clock;
    private final long dailyProductId;

    EventPayoutService(PayoutClaimService claims, PayoutRetryClaimService retryClaims, PayoutExecutionService execution,
                       PayoutFailureService failureRecorder, PayoutReconciliationService reconciliation, Clock clock,
                       @Value("${event-payout.daily-product-id}") long dailyProductId) {
        this.claims = claims;
        this.retryClaims = retryClaims;
        this.execution = execution;
        this.failureRecorder = failureRecorder;
        this.reconciliation = reconciliation;
        this.clock = clock;
        this.dailyProductId = dailyProductId;
    }

    /** 신뢰된 내부 호출자의 일일 지급 요청이나 같은 업무키의 기존 지급을 처리한다. */
    @Transactional(propagation = Propagation.NEVER)
    public PayoutClaimResult requestCheckIn(String customerNo) {
        requireCustomerNo(customerNo);
        if (dailyProductId <= 0) {
            throw new IllegalStateException("일일 지급 상품이 설정되지 않았습니다.");
        }
        Instant receivedAt = clock.instant();
        var attempt = new PayoutClaimAttempt(customerNo, dailyProductId, receivedAt);
        PayoutClaimResult claim;
        try {
            claim = claims.claim(attempt);
        } catch (RuntimeException failure) {
            boolean duplicate = attempt.rolledBackBeforeCommit() && isBusinessKeyConflict(failure);
            claim = recoverClaim(attempt, failure, duplicate);
            if (!duplicate) {
                return claim; // 이번 TX1의 불명확한 커밋은 기존 선점 증거만 확인한다.
            }
        }
        if (claim.outcome() == PayoutClaimResult.Outcome.EXISTING && requiresReconciliation(claim, receivedAt)) {
            return claim.withReconciliation(reconciliation.reconcile(customerNo, claim.payoutId(), claim.tranUuid(),
                    receivedAt, claim.attemptNo()));
        }
        return executeClaimed(claim);
    }

    /** 당일 업무키와 무관하게 고객이 지정한 기존 지급 시도를 다시 확인한다. */
    @Transactional(propagation = Propagation.NEVER)
    public PayoutReconciliationResult recheckPayout(String customerNo, long payoutId, UUID targetUuid) {
        return reconciliation.reconcile(customerNo, payoutId, targetUuid, clock.instant(), null);
    }

    private boolean requiresReconciliation(PayoutClaimResult claim, Instant receivedAt) {
        return switch (claim.payoutStatus()) {
            case "COMPLETED", "FAILED" -> true;
            case "PROCESSING" -> !PayoutReconciliationTransaction.processingWindowOpen(
                    claim.processingStartedDatetime(), receivedAt);
            default -> false;
        };
    }

    /** 신뢰된 내부 호출자가 기존 실패 시도를 지정한 고객 재거래 요청을 처리한다. */
    @Transactional(propagation = Propagation.NEVER)
    public PayoutClaimResult requestRetry(String customerNo, long payoutId, UUID failedUuid) {
        requireCustomerNo(customerNo);
        if (payoutId <= 0 || failedUuid == null) {
            throw new IllegalArgumentException("재거래 지급 ID와 이전 실패 UUID가 필요합니다.");
        }
        return executeClaimed(claimRetry(customerNo, payoutId, failedUuid, clock.instant()));
    }

    private void requireCustomerNo(String customerNo) {
        if (customerNo == null || customerNo.isBlank() || customerNo.length() > 20) {
            throw new IllegalArgumentException("검증된 고객번호가 필요합니다.");
        }
    }

    private PayoutClaimResult claimRetry(String customerNo, long payoutId, UUID failedUuid, Instant receivedAt) {
        var write = new PayoutClaimWrite();
        try {
            return retryClaims.claim(customerNo, payoutId, failedUuid, receivedAt, write);
        } catch (RuntimeException failure) {
            if (write.candidateUuid() == null || write.rolledBackBeforeCommit()) {
                throw failure;
            }
            try {
                return retryClaims.findRecordedClaim(customerNo, payoutId, write);
            } catch (DataAccessException | TransactionException unavailable) {
                return PayoutClaimResult.pendingRetry(payoutId, write);
            }
        }
    }

    private PayoutClaimResult executeClaimed(PayoutClaimResult claim) {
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

    private PayoutClaimResult recoverClaim(PayoutClaimAttempt attempt, RuntimeException failure, boolean duplicate) {
        if (attempt.candidateUuid() == null || (attempt.rolledBackBeforeCommit() && !duplicate)) {
            throw failure;
        }
        try {
            return claims.findRecordedClaim(attempt, duplicate);
        } catch (DataAccessException | TransactionException unavailable) {
            return PayoutClaimResult.pending(attempt);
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
