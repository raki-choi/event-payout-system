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

    /** 실패한 TX2의 지급 시도, 판정, JDBC 분류와 원인 예외를 함께 보존한다. */
    private PayoutExecutionException(PayoutClaimResult claim, Outcome outcome, Reason reason, Throwable cause) {
        super("지급 실행 결과: " + outcome + " (" + reason + ")", cause);
        this.payoutId = claim.payoutId();
        this.tranUuid = claim.tranUuid();
        this.attemptNo = claim.attemptNo();
        this.outcome = outcome;
        this.reason = reason;
    }

    /** 본문 종료 전 전체 롤백이 관찰된 경우만 ROLLED_BACK으로 분류하고 나머지는 OUTCOME_UNKNOWN으로 남긴다. */
    static PayoutExecutionException from(PayoutClaimResult claim,
                                         PayoutExecutionService.CompletionObservation observation,
                                         RuntimeException failure) {
        Outcome outcome = observation.rolledBackBeforeCommit() ? Outcome.ROLLED_BACK : Outcome.OUTCOME_UNKNOWN;
        return new PayoutExecutionException(claim, outcome, reasonOf(failure), failure);
    }

    /** JDBC 예외 체인의 MySQL 1213과 1205를 구분한다. 전체 롤백 여부는 트랜잭션 관찰값에서 확인한다. */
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

    /** 실행 오류가 발생한 지급 마스터의 식별자다. */
    public long getPayoutId() { return payoutId; }
    /** 실행 실패 뒤 계좌 원장 증거를 조회하는 데 사용하는 시도 UUID다. */
    public UUID getTranUuid() { return tranUuid; }
    /** 실행 요청이 대상으로 삼았던 지급 시도번호다. */
    public Integer getAttemptNo() { return attemptNo; }
    /** 이번 TX2 호출의 트랜잭션 결과 판정이다. */
    public Outcome getOutcome() { return outcome; }
    /** 저장할 실패 코드와 메시지를 선택하는 데 사용하는 오류 유형이다. */
    public Reason getReason() { return reason; }
    /** TX2 판정과 별개로 확인한 TX3 실패 기록의 결과다. */
    public FailureRecordOutcome getFailureRecordOutcome() { return failureRecordOutcome; }

    /** 별도 실패 기록 경로의 결과를 원래 TX2 예외에 추가한다. */
    void reportFailureRecordOutcome(FailureRecordOutcome outcome) {
        this.failureRecordOutcome = outcome;
    }
}
