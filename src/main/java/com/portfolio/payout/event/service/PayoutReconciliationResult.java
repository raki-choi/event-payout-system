package com.portfolio.payout.event.service;

import java.util.UUID;

/** 판정과 저장된 상태를 함께 전달한다. 확인하지 못한 상태나 시도번호는 null이다. */
public record PayoutReconciliationResult(
        Outcome outcome,
        Reason reason,
        long payoutId,
        UUID targetUuid,
        UUID currentUuid,
        Integer attemptNo,
        String payoutStatus
) {
    /** 지급 마스터 잠금이 경합하면 고객에게 잠시 후 다시 요청하도록 안내한다. */
    public String customerMessage() {
        return outcome == Outcome.PAYOUT_BUSY ? "지급 처리 중입니다. 잠시 후 다시 시도해 주세요." : null;
    }

    public enum Outcome {
        ALREADY_COMPLETED, RETRY_ALLOWED, REVIEW_REQUIRED, STILL_PROCESSING, ATTEMPT_CHANGED, PAYOUT_BUSY, OUTCOME_UNKNOWN
    }

    public enum Reason {
        VERIFIED_PAYMENT,
        VERIFIED_FAILED_UNPAID,
        PROCESSING_EXPIRED,
        PAYMENT_EVIDENCE,
        INCONSISTENT_LEDGER,
        ALREADY_UNDER_REVIEW,
        PROCESSING_WINDOW_OPEN,
        UUID_CHANGED,
        ATTEMPT_NUMBER_CHANGED,
        PAYOUT_NOT_FOUND,
        MASTER_LOCK_CONTENDED,
        DATABASE_OR_COMMIT_UNCONFIRMED
    }
}
