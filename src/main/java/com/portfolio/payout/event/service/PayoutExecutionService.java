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

    PayoutExecutionService(EventPayoutRepository payouts, EventPayoutHistoryRepository history,
                           DepositTransferService transfers, Clock clock) {
        this.payouts = payouts;
        this.history = history;
        this.transfers = transfers;
        this.clock = clock;
    }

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

        @Override
        public void afterCompletion(int status) {
            this.status = status;
        }

        boolean rolledBackBeforeCommit() {
            // 본문이 끝난 뒤 발생한 커밋 단계 예외는 콜백만으로 미지급을 확정하지 않는다.
            return !bodyCompleted && status == STATUS_ROLLED_BACK;
        }
    }
}
