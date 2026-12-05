package com.portfolio.payout.event.service;

import com.portfolio.payout.deposit.service.DepositTransferService;
import com.portfolio.payout.deposit.service.TransferCommand;
import com.portfolio.payout.event.domain.EventPayoutHistory;
import com.portfolio.payout.event.repository.EventPayoutHistoryRepository;
import com.portfolio.payout.event.repository.EventPayoutRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

@Service
class PayoutExecutionService {

    private final EventPayoutRepository payouts;
    private final EventPayoutHistoryRepository history;
    private final DepositTransferService transfers;
    private final Clock clock;

    /** 잠금으로 보호되는 지급 원장과 같은 트랜잭션에 참여하는 계좌이체 서비스를 연결한다. */
    PayoutExecutionService(EventPayoutRepository payouts, EventPayoutHistoryRepository history,
                           DepositTransferService transfers, Clock clock) {
        this.payouts = payouts;
        this.history = history;
        this.transfers = transfers;
        this.clock = clock;
    }

    /**
     * 마스터를 잠근 뒤 선점된 UUID와 시도 이력을 다시 확인한다.
     * 계좌 잔액·입출금 원장·완료 마스터·완료 이력을 같은 TX2에서 확정한다.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED, timeout = 60)
    public PayoutClaimResult execute(PayoutClaimResult claim, CompletionObservation observation) {
        TransactionSynchronizationManager.registerSynchronization(observation);
        if (claim.outcome() != PayoutClaimResult.Outcome.CLAIMED) {
            throw new IllegalArgumentException("확정된 지급 선점만 실행할 수 있습니다.");
        }

        var payout = payouts.findByIdForUpdate(claim.payoutId())
                .orElseThrow(() -> new IllegalStateException("지급 마스터가 존재하지 않습니다."));
        payout.requireProcessingAttempt(claim.tranUuid());
        var attemptHistory = history.findByTranUuidOrderByTranSeqAsc(claim.tranUuid());
        if (payout.getCompletedDatetime() != null || !PayoutAttemptHistory.isProcessing(payout, attemptHistory, claim.attemptNo())) {
            throw new IllegalStateException("현재 지급 시도의 처리 이력이 일치하지 않습니다.");
        }
        int nextSequence = Math.addExact(attemptHistory.getLast().getTranSeq(), 1);

        transfers.transfer(new TransferCommand(payout.getDebitAccountNo(), payout.getCreditAccountNo(),
                payout.getPayoutAmount(), payout.getTranUuid(), payout.getTranDate()));
        LocalDateTime completedAt = LocalDateTime.ofInstant(
                clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        payout.complete(claim.tranUuid(), completedAt);
        history.saveAndFlush(EventPayoutHistory.fromPayout(payout, claim.attemptNo(), nextSequence,
                "COMPLETED", null, null, "SYSTEM", "PAYOUT_EXECUTION", completedAt));

        PayoutClaimResult completed = PayoutClaimResult.from(PayoutClaimResult.Outcome.COMPLETED, payout,
                claim.attemptNo());
        observation.bodyCompleted = true;
        return completed;
    }

    static final class CompletionObservation implements TransactionSynchronization {
        private boolean bodyCompleted;
        private int status = STATUS_UNKNOWN;

        /** TX2 종료 콜백의 상태를 보존해 본문 예외와 커밋 단계 오류를 구분할 수 있게 한다. */
        @Override
        public void afterCompletion(int status) {
            this.status = status;
        }

        /** 본문이 끝나기 전에 롤백된 경우만 이번 TX2의 전체 롤백 확정으로 본다. */
        boolean rolledBackBeforeCommit() {
            return !bodyCompleted && status == STATUS_ROLLED_BACK;
        }
    }
}
