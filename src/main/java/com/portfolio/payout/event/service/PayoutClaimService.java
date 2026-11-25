package com.portfolio.payout.event.service;

import com.portfolio.payout.event.domain.EventPayout;
import com.portfolio.payout.event.domain.EventPayoutHistory;
import com.portfolio.payout.event.repository.EventPayoutHistoryRepository;
import com.portfolio.payout.event.repository.EventPayoutRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

import static com.portfolio.payout.event.service.PayoutClaimResult.Outcome.CLAIMED;
import static com.portfolio.payout.event.service.PayoutClaimResult.Outcome.EXISTING;

@Service
class PayoutClaimService {

    private final EventPayoutRepository payouts;
    private final EventPayoutHistoryRepository history;
    private final PayoutEligibilityPolicy eligibility;
    private final SecureRandom random;

    PayoutClaimService(EventPayoutRepository payouts, EventPayoutHistoryRepository history,
                       PayoutEligibilityPolicy eligibility, SecureRandom random) {
        this.payouts = payouts;
        this.history = history;
        this.eligibility = eligibility;
        this.random = random;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED, timeout = 60)
    public PayoutClaimResult claim(PayoutClaimAttempt attempt) {
        Optional<EventPayout> existing = findPayout(attempt);
        if (existing.isPresent()) {
            return PayoutClaimResult.from(EXISTING, existing.get());
        }

        var eligible = eligibility.verify(attempt);
        long amount = random.nextLong(eligible.maxAmount()) + 1;
        UUID uuid = UUID.randomUUID();
        LocalDateTime now = attempt.receivedAtUtc();
        EventPayout payout = new EventPayout(eligible.eventId(), attempt.productId(), eligible.customerNo(),
                attempt.periodKey(), eligible.debitAccount(), eligible.creditAccount(), uuid,
                attempt.businessTime().toLocalDate(), amount, now);
        attempt.observeFirstWrite(uuid);
        payouts.saveAndFlush(payout);
        history.saveAndFlush(EventPayoutHistory.fromPayout(payout, 1, 1, "PROCESSING",
                null, null, "CUSTOMER", eligible.customerNo(), now));
        attempt.markWritesFlushed();
        return PayoutClaimResult.from(CLAIMED, payout);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED, readOnly = true, timeout = 60)
    public PayoutClaimResult findRecordedClaim(PayoutClaimAttempt attempt, boolean duplicate) {
        return findPayout(attempt)
                .filter(payout -> duplicate || payout.getTranUuid().equals(attempt.candidateUuid()))
                .filter(this::hasInitialHistory)
                .map(payout -> PayoutClaimResult.from(EXISTING, payout))
                .orElseGet(() -> PayoutClaimResult.pending(attempt));
    }

    private Optional<EventPayout> findPayout(PayoutClaimAttempt attempt) {
        return payouts.findByCustomerNoAndEventProductIdAndPayoutPeriodKey(
                attempt.customerNo(), attempt.productId(), attempt.periodKey());
    }

    private boolean hasInitialHistory(EventPayout payout) {
        return history.findByTranUuidAndTranSeq(payout.getTranUuid(), 1)
                .filter(first -> first.getPayoutId().equals(payout.getPayoutId())
                        && first.getAttemptNo() == 1
                        && "PROCESSING".equals(first.getTranStatus())
                        && first.getCustomerNo().equals(payout.getCustomerNo())
                        && first.getEventProductId().equals(payout.getEventProductId())
                        && first.getPayoutPeriodKey().equals(payout.getPayoutPeriodKey())
                        && first.getTranDate().equals(payout.getTranDate()))
                .isPresent();
    }
}
