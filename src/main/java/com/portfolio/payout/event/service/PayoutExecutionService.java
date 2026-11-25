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

    private static final int INITIAL_ATTEMPT_NO = 1;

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

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public PayoutClaimResult execute(PayoutClaimResult claim, CompletionObservation observation) {
        TransactionSynchronizationManager.registerSynchronization(observation);
        if (claim.outcome() != PayoutClaimResult.Outcome.CLAIMED) {
            throw new IllegalArgumentException("확정된 신규 선점만 지급할 수 있습니다.");
        }

        var payout = payouts.findByIdForUpdate(claim.payoutId())
                .orElseThrow(() -> new IllegalStateException("지급 마스터가 존재하지 않습니다."));
        payout.requireProcessingAttempt(claim.tranUuid());
        var latest = history.findTopByTranUuidOrderByTranSeqDesc(payout.getTranUuid())
                .filter(entry -> entry.getPayoutId().equals(payout.getPayoutId())
                        && "PROCESSING".equals(entry.getTranStatus())
                        && entry.getCustomerNo().equals(payout.getCustomerNo())
                        && entry.getEventProductId().equals(payout.getEventProductId())
                        && entry.getPayoutPeriodKey().equals(payout.getPayoutPeriodKey())
                        && entry.getTranDate().equals(payout.getTranDate()))
                .orElseThrow(() -> new IllegalStateException("현재 지급 시도의 처리 이력이 일치하지 않습니다."));
        if (history.existsByTranUuidAndAttemptNoNot(payout.getTranUuid(), INITIAL_ATTEMPT_NO)) {
            throw new IllegalStateException("최초 지급 UUID에 다른 시도번호의 이력이 존재합니다.");
        }
        int nextSequence = Math.addExact(latest.getTranSeq(), 1);

        transfers.transfer(new TransferCommand(payout.getDebitAccountNo(), payout.getCreditAccountNo(),
                payout.getPayoutAmount(), payout.getTranUuid(), payout.getTranDate()));
        LocalDateTime completedAt = LocalDateTime.ofInstant(
                clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        payout.complete(claim.tranUuid(), completedAt);
        history.saveAndFlush(EventPayoutHistory.fromPayout(payout, latest.getAttemptNo(), nextSequence,
                "COMPLETED", null, null, "SYSTEM", "PAYOUT_EXECUTION", completedAt));

        PayoutClaimResult completed = PayoutClaimResult.from(PayoutClaimResult.Outcome.COMPLETED, payout);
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
