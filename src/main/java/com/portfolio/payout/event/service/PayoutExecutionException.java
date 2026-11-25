package com.portfolio.payout.event.service;

import java.sql.SQLException;
import java.util.UUID;

public final class PayoutExecutionException extends RuntimeException {

    public enum Outcome {
        /** 이번 TX2 호출의 롤백. 동일 지급 건의 과거 이체 여부는 별도로 확인해야 한다. */
        ROLLED_BACK,
        /** 이번 TX2 호출에서 COMMIT 성공 여부를 확인하지 못했다. */
        OUTCOME_UNKNOWN
    }

    public enum Reason {
        DEADLOCK, LOCK_TIMEOUT, OTHER
    }

    /** 원래 TX2 결과와 별도로 보고하는 실패 기록 경로의 결과다. */
    public enum FailureRecordOutcome {
        NOT_ATTEMPTED, RECORDED, REJECTED, UNAVAILABLE, OUTCOME_UNKNOWN
    }

    private final long payoutId;
    private final UUID tranUuid;
    private final Integer attemptNo;
    private final Outcome outcome;
    private final Reason reason;
    private FailureRecordOutcome failureRecordOutcome = FailureRecordOutcome.NOT_ATTEMPTED;

    private PayoutExecutionException(PayoutClaimResult claim, Outcome outcome, Reason reason, Throwable cause) {
        super("지급 실행 결과: " + outcome + " (" + reason + ")", cause);
        this.payoutId = claim.payoutId();
        this.tranUuid = claim.tranUuid();
        this.attemptNo = claim.attemptNo();
        this.outcome = outcome;
        this.reason = reason;
    }

    static PayoutExecutionException from(PayoutClaimResult claim,
                                         PayoutExecutionService.CompletionObservation observation,
                                         RuntimeException failure) {
        Outcome outcome = observation.rolledBackBeforeCommit() ? Outcome.ROLLED_BACK : Outcome.OUTCOME_UNKNOWN;
        return new PayoutExecutionException(claim, outcome, reasonOf(failure), failure);
    }

    private static Reason reasonOf(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                for (SQLException current = sql; current != null; current = current.getNextException()) {
                    switch (current.getErrorCode()) {
                        case 1213 -> { return Reason.DEADLOCK; }
                        case 1205 -> { return Reason.LOCK_TIMEOUT; }
                        default -> { }
                    }
                }
            }
        }
        return Reason.OTHER;
    }

    public long getPayoutId() { return payoutId; }
    public UUID getTranUuid() { return tranUuid; }
    public Integer getAttemptNo() { return attemptNo; }
    public Outcome getOutcome() { return outcome; }
    public Reason getReason() { return reason; }
    public FailureRecordOutcome getFailureRecordOutcome() { return failureRecordOutcome; }

    void reportFailureRecordOutcome(FailureRecordOutcome outcome) {
        this.failureRecordOutcome = outcome;
    }
}
