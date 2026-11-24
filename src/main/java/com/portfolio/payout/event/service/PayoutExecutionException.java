package com.portfolio.payout.event.service;

import java.sql.SQLException;
import java.util.UUID;

public final class PayoutExecutionException extends RuntimeException {

    public enum Outcome {
        ROLLED_BACK, OUTCOME_UNKNOWN
    }

    public enum Reason {
        DEADLOCK, LOCK_TIMEOUT, OTHER
    }

    private final long payoutId;
    private final UUID tranUuid;
    private final Outcome outcome;
    private final Reason reason;

    private PayoutExecutionException(PayoutClaimResult claim, Outcome outcome, Reason reason, Throwable cause) {
        super("지급 실행 결과: " + outcome + " (" + reason + ")", cause);
        this.payoutId = claim.payoutId();
        this.tranUuid = claim.tranUuid();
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
    public Outcome getOutcome() { return outcome; }
    public Reason getReason() { return reason; }
}
