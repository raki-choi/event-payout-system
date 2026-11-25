package com.portfolio.payout.event.service;

import com.portfolio.payout.deposit.repository.AccountEntryRepository;
import com.portfolio.payout.event.domain.EventPayout;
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
import java.util.UUID;

import static com.portfolio.payout.event.service.PayoutExecutionException.FailureRecordOutcome.NOT_ATTEMPTED;
import static com.portfolio.payout.event.service.PayoutExecutionException.FailureRecordOutcome.RECORDED;
import static com.portfolio.payout.event.service.PayoutExecutionException.FailureRecordOutcome.REJECTED;
import static com.portfolio.payout.event.service.PayoutExecutionException.Outcome.ROLLED_BACK;

@Service
class PayoutFailureService {

    private static final int INITIAL_ATTEMPT_NO = 1;

    private final EventPayoutRepository payouts;
    private final EventPayoutHistoryRepository history;
    private final AccountEntryRepository entries;
    private final Clock clock;

    PayoutFailureService(EventPayoutRepository payouts, EventPayoutHistoryRepository history,
                         AccountEntryRepository entries, Clock clock) {
        this.payouts = payouts;
        this.history = history;
        this.entries = entries;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED, readOnly = true)
    public boolean hasPaymentEvidence(UUID uuid) {
        return entries.existsByTranUuid(uuid);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public PayoutExecutionException.FailureRecordOutcome recordFailure(
            PayoutExecutionException executionFailure, CompletionObservation observation) {
        if (executionFailure.getOutcome() != ROLLED_BACK) {
            return NOT_ATTEMPTED;
        }
        TransactionSynchronizationManager.registerSynchronization(observation);
        var payout = payouts.findByIdForUpdate(executionFailure.getPayoutId()).orElse(null);
        UUID uuid = executionFailure.getTranUuid();
        if (payout == null || !"PROCESSING".equals(payout.getPayoutStatus())
                || !payout.getTranUuid().equals(uuid) || payout.getCompletedDatetime() != null) {
            return REJECTED;
        }

        var attemptHistory = history.findByTranUuidOrderByTranSeqAsc(uuid);
        if (attemptHistory.isEmpty() || attemptHistory.getFirst().getTranSeq() != 1
                || attemptHistory.stream().anyMatch(entry -> !matchesProcessingHistory(payout, entry))
                || entries.existsByTranUuid(uuid)) {
            return REJECTED;
        }

        var latest = attemptHistory.getLast();
        int nextSequence = Math.addExact(latest.getTranSeq(), 1);
        var failedAt = LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        var details = failureDetails(executionFailure.getReason());
        observation.writesStarted = true;
        payout.fail(uuid, failedAt);
        history.saveAndFlush(EventPayoutHistory.fromPayout(payout, latest.getAttemptNo(), nextSequence,
                "FAILED", details.code(), details.message(), "SYSTEM", "PAYOUT_FAILURE", failedAt));
        observation.writesReadyForCommit = true;
        return RECORDED;
    }

    private boolean matchesProcessingHistory(EventPayout payout, EventPayoutHistory entry) {
        return payout.getTranUuid().equals(entry.getTranUuid())
                && payout.getPayoutId().equals(entry.getPayoutId())
                && entry.getAttemptNo() == INITIAL_ATTEMPT_NO
                && "PROCESSING".equals(entry.getTranStatus())
                && payout.getCustomerNo().equals(entry.getCustomerNo())
                && payout.getEventProductId().equals(entry.getEventProductId())
                && payout.getPayoutPeriodKey().equals(entry.getPayoutPeriodKey())
                && payout.getTranDate().equals(entry.getTranDate());
    }

    private FailureDetails failureDetails(PayoutExecutionException.Reason reason) {
        return switch (reason) {
            case DEADLOCK -> new FailureDetails("MYSQL_1213", "지급 실행 중 데드락으로 TX2를 롤백했습니다.");
            case LOCK_TIMEOUT -> new FailureDetails("MYSQL_1205", "잠금 대기 초과로 TX2 전체를 롤백했습니다.");
            case OTHER -> new FailureDetails("TX2_ROLLED_BACK", "지급 실행 중 오류로 TX2를 롤백했습니다.");
        };
    }

    private record FailureDetails(String code, String message) { }

    static final class CompletionObservation implements TransactionSynchronization {
        private boolean writesStarted;
        private boolean writesReadyForCommit;
        private int status = STATUS_UNKNOWN;

        @Override
        public void afterCompletion(int status) {
            this.status = status;
        }

        boolean outcomeUnknown() {
            return writesStarted && (writesReadyForCommit || status != STATUS_ROLLED_BACK);
        }
    }
}
