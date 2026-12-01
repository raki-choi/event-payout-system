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

    /** 각 지급 단계의 독립 트랜잭션을 Spring 빈으로 호출할 수 있게 연결하고 서버 지정 일일 상품을 사용한다. */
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

    /**
     * 신뢰된 내부 호출자의 일일 지급 요청을 받는다. 확정 선점만 TX2로 진행한다.
     * 기존 지급은 접수 시각과 상태를 기준으로 대사가 필요한지 판단한다.
     */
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

    /** 당일 업무키 조회를 거치지 않고 고객이 지정한 지급 ID와 UUID로 기존 시도를 대사한다. */
    @Transactional(propagation = Propagation.NEVER)
    public PayoutReconciliationResult recheckPayout(String customerNo, long payoutId, UUID targetUuid) {
        return reconciliation.reconcile(customerNo, payoutId, targetUuid, clock.instant(), null);
    }

    /** 완료·실패 상태와 대기 시간이 만료된 처리 중 시도만 기존 지급 조회에서 TX4로 보낸다. */
    private boolean requiresReconciliation(PayoutClaimResult claim, Instant receivedAt) {
        return switch (claim.payoutStatus()) {
            case "COMPLETED", "FAILED" -> true;
            case "PROCESSING" -> !PayoutReconciliationTransaction.processingWindowOpen(
                    claim.processingStartedDatetime(), receivedAt);
            default -> false;
        };
    }

    /**
     * 신뢰된 내부 호출자가 지정한 실패 시도를 대상으로 별도 재거래를 접수한다.
     * 새 시도의 선점이 정상 커밋된 경우에만 TX2로 진행한다.
     */
    @Transactional(propagation = Propagation.NEVER)
    public PayoutClaimResult requestRetry(String customerNo, long payoutId, UUID failedUuid) {
        requireCustomerNo(customerNo);
        if (payoutId <= 0 || failedUuid == null) {
            throw new IllegalArgumentException("재거래 지급 ID와 이전 실패 UUID가 필요합니다.");
        }
        return executeClaimed(claimRetry(customerNo, payoutId, failedUuid, clock.instant()));
    }

    /** 신뢰된 호출자가 넘긴 고객번호의 형식과 저장 길이를 확인한다. */
    private void requireCustomerNo(String customerNo) {
        if (customerNo == null || customerNo.isBlank() || customerNo.length() > 20) {
            throw new IllegalArgumentException("검증된 고객번호가 필요합니다.");
        }
    }

    /** 재거래 선점 중 커밋 결과가 불명확하면 별도 조회로 새 UUID의 저장 여부를 확인한다. */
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

    /** 정상 커밋된 선점을 한 번 실행한다. 본문 오류와 전체 롤백이 확인된 호출만 실패 기록 경로로 보낸다. */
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

    /**
     * 계좌 원장을 먼저 확인하고 해당 UUID의 기록이 없으면 TX3에 실패 확정을 맡긴다.
     * 원래 TX2 예외에 실패 기록 결과와 후처리 예외를 보존한다.
     */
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

    /**
     * 최초 선점의 업무키 경쟁 또는 커밋 결과 불명확을 원장 조회로 확인한다.
     * 커밋 근거를 읽을 수 없으면 결과를 보류한다.
     */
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

    /** MySQL 1062와 지급 업무키 제약명이 일치하는 경우만 동시 최초 선점의 충돌로 분류한다. */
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
