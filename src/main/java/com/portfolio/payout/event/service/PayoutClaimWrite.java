package com.portfolio.payout.event.service;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;

final class PayoutClaimWrite implements TransactionSynchronization {

    private UUID candidateUuid;
    private int attemptNo;
    private boolean writesFlushed;
    private int completion = STATUS_UNKNOWN;

    void observeFirstWrite(UUID uuid, int attemptNo) {
        candidateUuid = uuid;
        this.attemptNo = attemptNo;
        TransactionSynchronizationManager.registerSynchronization(this);
    }

    void markWritesFlushed() {
        writesFlushed = true;
    }

    @Override
    public void afterCompletion(int status) {
        completion = status;
    }

    boolean rolledBackBeforeCommit() {
        return !writesFlushed && completion == STATUS_ROLLED_BACK;
    }

    UUID candidateUuid() { return candidateUuid; }
    int attemptNo() { return attemptNo; }
}
