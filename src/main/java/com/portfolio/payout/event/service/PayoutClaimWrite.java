package com.portfolio.payout.event.service;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;

final class PayoutClaimWrite implements TransactionSynchronization {

    private UUID candidateUuid;
    private int attemptNo;
    private boolean writesFlushed;
    private int completion = STATUS_UNKNOWN;

    /** 쓰기 전에 후보 UUID와 시도번호를 기억하고 현재 트랜잭션의 종료 콜백을 등록한다. */
    void observeFirstWrite(UUID uuid, int attemptNo) {
        candidateUuid = uuid;
        this.attemptNo = attemptNo;
        TransactionSynchronizationManager.registerSynchronization(this);
    }

    /** 두 선점 레코드가 flush되어 커밋을 시도할 수 있는 시점에 도달했음을 표시한다. */
    void markWritesFlushed() {
        writesFlushed = true;
    }

    /** Spring이 통지한 트랜잭션 종료 상태를 보존해 전체 롤백을 확인한다. */
    @Override
    public void afterCompletion(int status) {
        completion = status;
    }

    /** 쓰기 flush 완료 전에 전체 롤백이 확인된 경우만 커밋 시도 전 실패로 분류한다. */
    boolean rolledBackBeforeCommit() {
        return !writesFlushed && completion == STATUS_ROLLED_BACK;
    }

    /** 커밋 결과 확인에 사용할 후보 UUID다. 첫 쓰기를 관찰하기 전에는 null이다. */
    UUID candidateUuid() { return candidateUuid; }
    /** 현재 후보에 배정한 지급 시도번호다. */
    int attemptNo() { return attemptNo; }
}
