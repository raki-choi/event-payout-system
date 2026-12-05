package com.portfolio.payout.event.service;

import com.portfolio.payout.deposit.domain.Account;
import com.portfolio.payout.deposit.domain.AccountEntry;
import com.portfolio.payout.deposit.repository.AccountEntryRepository;
import com.portfolio.payout.deposit.repository.AccountRepository;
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
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.portfolio.payout.event.service.PayoutReconciliationResult.Outcome;
import static com.portfolio.payout.event.service.PayoutReconciliationResult.Outcome.*;
import static com.portfolio.payout.event.service.PayoutReconciliationResult.Reason;
import static com.portfolio.payout.event.service.PayoutReconciliationResult.Reason.*;

@Service
class PayoutReconciliationTransaction {

    private static final long PROCESSING_EXPIRY_SECONDS = 600;
    private static final String PROCESSOR = "PAYOUT_RECONCILIATION";
    private static final String PROCESSING = "PROCESSING";
    private static final String FAILED = "FAILED";
    private static final String COMPLETED = "COMPLETED";
    private static final String UNDER_REVIEW = "REVIEW_REQUIRED";

    private final EventPayoutRepository payouts;
    private final EventPayoutHistoryRepository history;
    private final AccountEntryRepository entries;
    private final AccountRepository accounts;
    private final Clock clock;

    /** TX4에서 비교할 지급 마스터, 상태 이력, 계좌와 입출금 원장에 연결한다. */
    PayoutReconciliationTransaction(EventPayoutRepository payouts, EventPayoutHistoryRepository history,
                                    AccountEntryRepository entries, AccountRepository accounts, Clock clock) {
        this.payouts = payouts;
        this.history = history;
        this.entries = entries;
        this.accounts = accounts;
        this.clock = clock;
    }

    /**
     * 지급 마스터를 NOWAIT로 잠근 뒤 현재 고객·시도와 전체 이력·계좌 원장을 대조한다.
     * 미지급이 확인된 만료 시도는 실행을 종결한다. 이상 시도는 안전하게 이력을 추가할 수 있을 때 운영 검토로 전환한다.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED, timeout = 60)
    public PayoutReconciliationResult reconcile(String customerNo, long payoutId, UUID targetUuid,
                                                 Instant receivedAt, Integer expectedAttemptNo,
                                                 LockObservation observation) {
        TransactionSynchronizationManager.registerSynchronization(observation);
        Optional<EventPayout> lockedPayout;
        try {
            lockedPayout = payouts.findByIdForUpdateNoWait(payoutId);
        } catch (RuntimeException failure) {
            observation.lookupFailure = failure;
            throw failure;
        }

        var payout = lockedPayout.filter(row -> row.getCustomerNo().equals(customerNo)).orElse(null);
        if (payout == null) {
            return new PayoutReconciliationResult(OUTCOME_UNKNOWN, PAYOUT_NOT_FOUND,
                    payoutId, targetUuid, null, null, null);
        }
        if (!targetUuid.equals(payout.getTranUuid())) {
            return result(payout, targetUuid, null, ATTEMPT_CHANGED, UUID_CHANGED);
        }

        var status = payout.getPayoutStatus();
        if (UNDER_REVIEW.equals(status)) {
            return result(payout, targetUuid, null, REVIEW_REQUIRED, ALREADY_UNDER_REVIEW);
        }
        if (PROCESSING.equals(status) && processingWindowOpen(payout.getProcessingStartedDatetime(), receivedAt)) {
            return result(payout, targetUuid, null, STILL_PROCESSING, PROCESSING_WINDOW_OPEN);
        }

        var attempts = history.findByPayoutIdOrderByPayoutHistoryIdAsc(payoutId).stream()
                .collect(Collectors.groupingBy(EventPayoutHistory::getTranUuid));
        attempts.values().forEach(rows -> rows.sort(Comparator.comparing(EventPayoutHistory::getTranSeq)));
        var currentRows = attempts.computeIfAbsent(targetUuid, ignored -> List.of());
        var currentAttemptNo = identifyCurrentAttempt(currentRows, attempts);
        if (expectedAttemptNo != null && currentAttemptNo != null && !expectedAttemptNo.equals(currentAttemptNo)) {
            return result(payout, targetUuid, currentAttemptNo, ATTEMPT_CHANGED, ATTEMPT_NUMBER_CHANGED);
        }

        boolean foreignUuid = hasForeignUuid(payoutId, attempts.keySet());
        boolean validHistory = !foreignUuid && validHistory(payout, attempts, currentAttemptNo);
        var accountEntries = entries.findByTranUuidIn(attempts.keySet()).stream()
                .collect(Collectors.groupingBy(AccountEntry::getTranUuid));
        var currentEntries = accountEntries.getOrDefault(targetUuid, List.of());
        boolean previousPayment = accountEntries.keySet().stream().anyMatch(uuid -> !targetUuid.equals(uuid));

        var debit = accounts.findById(payout.getDebitAccountNo()).orElse(null);
        var credit = accounts.findById(payout.getCreditAccountNo()).orElse(null);
        boolean validMaster = validMaster(payout, debit, credit);
        if (validMaster && validHistory && !previousPayment) {
            if (COMPLETED.equals(status) && validPayment(payout, currentEntries, debit, credit)) {
                return result(payout, targetUuid, currentAttemptNo, ALREADY_COMPLETED, VERIFIED_PAYMENT);
            }
            if (currentEntries.isEmpty()) {
                if (FAILED.equals(status)) {
                    return result(payout, targetUuid, currentAttemptNo, RETRY_ALLOWED, VERIFIED_FAILED_UNPAID);
                }
                if (PROCESSING.equals(status) && canAppend(currentRows)) {
                    appendOutcome(payout, currentRows, FAILED, "PAYOUT_PROCESSING_EXPIRED",
                            "장기 미완료 지급 시도의 실행 권한이 종료되었습니다.");
                    return result(payout, targetUuid, currentAttemptNo, RETRY_ALLOWED, PROCESSING_EXPIRED);
                }
            }
        }

        var reason = validMaster && validHistory && !COMPLETED.equals(status) && !accountEntries.isEmpty()
                ? PAYMENT_EVIDENCE : INCONSISTENT_LEDGER;
        if (PROCESSING.equals(status) && currentAttemptNo != null && canAppend(currentRows)
                && PayoutAttemptHistory.hasStatus(payout, currentRows, targetUuid, PROCESSING)
                && (!foreignUuid || !hasForeignUuid(payoutId, List.of(targetUuid)))) {
            appendOutcome(payout, currentRows, UNDER_REVIEW, "PAYOUT_LEDGER_INCONSISTENT",
                    "지급 마스터, 상태 이력 또는 계좌 원장을 운영자가 확인해야 합니다.");
        }
        return result(payout, targetUuid, currentAttemptNo, REVIEW_REQUIRED, reason);
    }

    /** 현재 시도의 UTC 시작 시각부터 서버 접수까지 600초 미만인지 확인한다. 정확히 600초부터 대사할 수 있다. */
    static boolean processingWindowOpen(LocalDateTime startedAtUtc, Instant receivedAt) {
        return receivedAt.isBefore(startedAtUtc.toInstant(ZoneOffset.UTC).plusSeconds(PROCESSING_EXPIRY_SECONDS));
    }

    /** 현재 UUID의 이력이 하나의 시도번호를 공유하고 모든 이전 UUID보다 번호가 클 때만 그 값을 사용한다. */
    private Integer identifyCurrentAttempt(List<EventPayoutHistory> rows,
                                           Map<UUID, List<EventPayoutHistory>> attempts) {
        if (rows.isEmpty()) {
            return null;
        }
        var attemptNo = rows.getFirst().getAttemptNo();
        boolean unambiguous = attemptNo > 0 && rows.stream().allMatch(row -> attemptNo.equals(row.getAttemptNo()))
                && attempts.values().stream().filter(other -> other != rows).flatMap(List::stream)
                        .allMatch(row -> row.getAttemptNo() < attemptNo);
        return unambiguous ? attemptNo : null;
    }

    /** 대상 UUID가 다른 지급 마스터의 현재 시도나 이력에 연결됐는지 확인한다. */
    private boolean hasForeignUuid(long payoutId, Collection<UUID> uuids) {
        return payouts.existsByTranUuidInAndPayoutIdNot(uuids, payoutId)
                || history.existsByTranUuidInAndPayoutIdNot(uuids, payoutId);
    }

    /** 각 UUID에 연속된 시도번호를 하나씩 대응시키고, 이전 시도는 FAILED, 현재 시도는 마스터와 같은 상태인지 확인한다. */
    private boolean validHistory(EventPayout payout, Map<UUID, List<EventPayoutHistory>> attempts,
                                 Integer currentAttemptNo) {
        if (currentAttemptNo == null || currentAttemptNo != attempts.size()) {
            return false;
        }
        var attemptNumbers = new HashSet<Integer>();
        for (var attempt : attempts.entrySet()) {
            var rows = attempt.getValue();
            var attemptNo = rows.getFirst().getAttemptNo();
            String expectedStatus = attempt.getKey().equals(payout.getTranUuid()) ? payout.getPayoutStatus() : FAILED;
            if (attemptNo < 1 || !attemptNumbers.add(attemptNo)
                    || rows.stream().anyMatch(row -> !attemptNo.equals(row.getAttemptNo()))
                    || !PayoutAttemptHistory.hasStatus(payout, rows, attempt.getKey(), expectedStatus)) {
                return false;
            }
        }
        return true;
    }

    /** 양쪽 계좌의 존재와 식별자, 수취계좌 소유자, 금액과 완료 시각이 대사 기준에 맞는지 확인한다. */
    private boolean validMaster(EventPayout payout, Account debit, Account credit) {
        return debit != null && credit != null && payout.getPayoutAmount() > 0
                && !debit.getAccountNo().equals(credit.getAccountNo())
                && payout.getDebitAccountNo().equals(debit.getAccountNo())
                && payout.getCreditAccountNo().equals(credit.getAccountNo())
                && payout.getCustomerNo().equals(credit.getCustomerNo())
                && COMPLETED.equals(payout.getPayoutStatus()) == (payout.getCompletedDatetime() != null);
    }

    /** 현재 UUID의 원장에 정확한 출금 음수와 입금 양수 내역이 한 건씩 있는지 확인한다. */
    private boolean validPayment(EventPayout payout, List<AccountEntry> rows, Account debit, Account credit) {
        return rows.size() == 2
                && rows.stream().filter(row -> matchesEntry(row, payout, debit, "DEBIT", -payout.getPayoutAmount())).count() == 1
                && rows.stream().filter(row -> matchesEntry(row, payout, credit, "CREDIT", payout.getPayoutAmount())).count() == 1;
    }

    /** 입출금 내역의 계좌와 소유자, UUID, 업무일, 유형과 부호 있는 금액을 대조한다. */
    private boolean matchesEntry(AccountEntry entry, EventPayout payout, Account account, String type, long amount) {
        return entry.getAccountNo().equals(account.getAccountNo()) && entry.getCustomerNo().equals(account.getCustomerNo())
                && entry.getTranUuid().equals(payout.getTranUuid()) && entry.getTranDate().equals(payout.getTranDate())
                && type.equals(entry.getTranType()) && entry.getTranAmount() == amount;
    }

    /** 기존 시도의 마지막 이력을 기준으로 정수 범위 안에서 다음 상태 순번을 발급할 수 있는지 확인한다. */
    private boolean canAppend(List<EventPayoutHistory> rows) {
        return !rows.isEmpty() && rows.getLast().getTranSeq() < Integer.MAX_VALUE;
    }

    /** 잠근 마스터의 상태를 변경하고 동일 UUID와 시도번호에 다음 이력을 추가해 같은 TX4에서 확정한다. */
    private void appendOutcome(EventPayout payout, List<EventPayoutHistory> rows,
                               String status, String errorCode, String errorMessage) {
        var recordedAt = LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        var last = rows.getLast();
        if (FAILED.equals(status)) {
            payout.fail(payout.getTranUuid(), recordedAt);
        } else {
            payout.requireReview(payout.getTranUuid(), recordedAt);
        }
        payouts.flush();
        history.save(EventPayoutHistory.fromPayout(payout, last.getAttemptNo(), last.getTranSeq() + 1,
                status, errorCode, errorMessage, "SYSTEM", PROCESSOR, recordedAt));
    }

    /** 대상 UUID와 잠금 아래 읽은 현재 시도 및 상태를 판정과 함께 반환한다. */
    private PayoutReconciliationResult result(EventPayout payout, UUID targetUuid, Integer attemptNo,
                                              Outcome outcome, Reason reason) {
        return new PayoutReconciliationResult(outcome, reason, payout.getPayoutId(), targetUuid, payout.getTranUuid(),
                attemptNo, payout.getPayoutStatus());
    }

    static final class LockObservation implements TransactionSynchronization {
        private RuntimeException lookupFailure;
        private int status = STATUS_UNKNOWN;

        /** TX4 종료 상태를 보존해 최초 잠금 오류가 전체 롤백으로 끝났는지 확인할 수 있게 한다. */
        @Override
        public void afterCompletion(int status) {
            this.status = status;
        }

        /** 최초 잠금 조회에서 포착한 동일 예외가 전체 롤백 뒤 호출자에게 전달됐는지 확인한다. */
        boolean rolledBackLookupFailure(RuntimeException failure) {
            return status == STATUS_ROLLED_BACK && lookupFailure == failure;
        }
    }
}
