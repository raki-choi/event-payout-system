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

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.portfolio.payout.event.service.PayoutClaimResult.Outcome.CLAIMED;
import static com.portfolio.payout.event.service.PayoutClaimResult.Outcome.EXISTING;

@Service
class PayoutRetryClaimService {

    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Seoul");

    private final EventPayoutRepository payouts;
    private final EventPayoutHistoryRepository history;
    private final AccountEntryRepository entries;
    private final PayoutEligibilityPolicy eligibility;

    PayoutRetryClaimService(EventPayoutRepository payouts, EventPayoutHistoryRepository history,
                            AccountEntryRepository entries, PayoutEligibilityPolicy eligibility) {
        this.payouts = payouts;
        this.history = history;
        this.entries = entries;
        this.eligibility = eligibility;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public PayoutClaimResult claim(String customerNo, long payoutId, UUID failedUuid, Instant receivedAt,
                                  PayoutClaimWrite write) {
        PayoutEligibilityPolicy.verifyWindow(LocalDateTime.ofInstant(receivedAt, BUSINESS_ZONE));
        var payout = payouts.findByIdForUpdate(payoutId)
                .filter(row -> row.getCustomerNo().equals(customerNo))
                .orElseThrow(() -> new IllegalArgumentException("요청 고객의 지급을 찾을 수 없습니다."));
        if (!"FAILED".equals(payout.getPayoutStatus()) || !failedUuid.equals(payout.getTranUuid())
                || payout.getCompletedDatetime() != null) {
            throw new IllegalStateException("재거래 가능한 실패 시도와 일치하지 않습니다.");
        }

        int nextAttemptNo = nextAttemptNo(payout);
        var startedAt = LocalDateTime.ofInstant(receivedAt.truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        eligibility.verifyRetry(payout, startedAt);
        UUID retryUuid = UUID.randomUUID();
        write.observeFirstWrite(retryUuid, nextAttemptNo);
        payout.startRetry(failedUuid, retryUuid, startedAt);
        history.saveAndFlush(EventPayoutHistory.fromPayout(payout, nextAttemptNo, 1, "PROCESSING",
                null, null, "CUSTOMER", customerNo, startedAt));
        write.markWritesFlushed();
        return PayoutClaimResult.from(CLAIMED, payout, nextAttemptNo);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED, readOnly = true)
    public PayoutClaimResult findRecordedClaim(String customerNo, long payoutId, PayoutClaimWrite write) {
        return payouts.findById(payoutId)
                .filter(row -> row.getCustomerNo().equals(customerNo) && row.getTranUuid().equals(write.candidateUuid()))
                .filter(row -> history.findByTranUuidAndTranSeq(write.candidateUuid(), 1)
                        .filter(first -> PayoutAttemptHistory.isFirstProcessing(row, first, write.attemptNo()))
                        .isPresent())
                .map(row -> PayoutClaimResult.from(EXISTING, row, write.attemptNo()))
                .orElseGet(() -> PayoutClaimResult.pendingRetry(payoutId, write));
    }

    private int nextAttemptNo(EventPayout payout) {
        var attempts = history.findByPayoutIdOrderByPayoutHistoryIdAsc(payout.getPayoutId()).stream()
                .collect(Collectors.groupingBy(EventPayoutHistory::getAttemptNo, TreeMap::new, Collectors.toList()));
        if (attempts.isEmpty()) {
            throw inconsistentHistory();
        }

        var uuids = new HashSet<UUID>();
        int expectedAttempt = 1;
        for (var attempt : attempts.entrySet()) {
            var rows = attempt.getValue();
            rows.sort(Comparator.comparing(EventPayoutHistory::getTranSeq));
            UUID uuid = rows.getFirst().getTranUuid();
            if (attempt.getKey() != expectedAttempt || !uuids.add(uuid) || !isFailedHistory(payout, rows, uuid)) {
                throw inconsistentHistory();
            }
            expectedAttempt = Math.incrementExact(expectedAttempt);
        }
        if (!payout.getTranUuid().equals(attempts.lastEntry().getValue().getFirst().getTranUuid())
                || history.existsByTranUuidInAndPayoutIdNot(uuids, payout.getPayoutId())) {
            throw inconsistentHistory();
        }
        if (entries.existsByTranUuidIn(uuids)) {
            throw new IllegalStateException("기존 지급 시도에 계좌 원장이 존재합니다.");
        }
        return expectedAttempt;
    }

    private boolean isFailedHistory(EventPayout payout, List<EventPayoutHistory> rows, UUID uuid) {
        if (rows.size() < 2 || rows.getFirst().getTranSeq() != 1) {
            return false;
        }
        int previousSequence = 0;
        for (int index = 0; index < rows.size(); index++) {
            var row = rows.get(index);
            int sequence = row.getTranSeq();
            String expectedStatus = index == rows.size() - 1 ? "FAILED" : "PROCESSING";
            if (sequence <= previousSequence || !expectedStatus.equals(row.getTranStatus())
                    || !uuid.equals(row.getTranUuid()) || !PayoutAttemptHistory.matchesPayout(payout, row)) {
                return false;
            }
            previousSequence = sequence;
        }
        return true;
    }

    private IllegalStateException inconsistentHistory() {
        return new IllegalStateException("재거래에 필요한 기존 지급 이력이 일치하지 않습니다.");
    }
}
