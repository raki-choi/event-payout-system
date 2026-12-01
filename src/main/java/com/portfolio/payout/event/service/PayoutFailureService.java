package com.portfolio.payout.event.service;

import com.portfolio.payout.deposit.repository.AccountEntryRepository;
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

    private final EventPayoutRepository payouts;
    private final EventPayoutHistoryRepository history;
    private final AccountEntryRepository entries;
    private final Clock clock;

    /** TX3에서 지급 마스터와 상태 이력을 보존하며 계좌 원장의 미지급 근거를 확인할 저장소를 연결한다. */
    PayoutFailureService(EventPayoutRepository payouts, EventPayoutHistoryRepository history,
                         AccountEntryRepository entries, Clock clock) {
        this.payouts = payouts;
        this.history = history;
        this.entries = entries;
        this.clock = clock;
    }

    /** TX2 종료 뒤 별도 읽기 트랜잭션에서 같은 UUID의 자금 이동 흔적을 찾는다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED, readOnly = true, timeout = 60)
    public boolean hasPaymentEvidence(UUID uuid) {
        return entries.existsByTranUuid(uuid);
    }

    /**
     * 이번 TX2의 전체 롤백이 확인된 뒤 TX3에서 마스터를 잠근다.
     * 현재 시도와 처리 이력이 일치하고 계좌 원장 흔적이 없을 때만 FAILED와 새 상태 이력을 함께 확정한다.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED, timeout = 60)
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
        if (!PayoutAttemptHistory.isProcessing(payout, attemptHistory, executionFailure.getAttemptNo())
                || entries.existsByTranUuid(uuid)) {
            return REJECTED;
        }

        var latest = attemptHistory.getLast();
        int nextSequence = Math.addExact(latest.getTranSeq(), 1);
        var failedAt = LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        var details = failureDetails(executionFailure.getReason());
        observation.writesStarted = true;
        payout.fail(uuid, failedAt);
        history.saveAndFlush(EventPayoutHistory.fromPayout(payout, executionFailure.getAttemptNo(), nextSequence,
                "FAILED", details.code(), details.message(), "SYSTEM", "PAYOUT_FAILURE", failedAt));
        observation.writesReadyForCommit = true;
        return RECORDED;
    }

    /** 확정 롤백의 원인을 원장에 저장할 제한된 오류 코드와 설명으로 변환한다. */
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

        /** TX3 종료 콜백의 상태를 보존해 쓰기 진행 시점과 함께 판정한다. */
        @Override
        public void afterCompletion(int status) {
            this.status = status;
        }

        /** 쓰기 시작 후 커밋 가능한 시점에 도달했거나 롤백을 확인하지 못한 오류의 기록 결과를 보류한다. */
        boolean outcomeUnknown() {
            return writesStarted && (writesReadyForCommit || status != STATUS_ROLLED_BACK);
        }
    }
}
