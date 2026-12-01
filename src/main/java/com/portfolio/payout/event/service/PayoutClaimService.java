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

    /** 최초 선점의 업무 검증, 금액 추첨, 마스터와 상태 이력 기록에 필요한 의존성을 연결한다. */
    PayoutClaimService(EventPayoutRepository payouts, EventPayoutHistoryRepository history,
                       PayoutEligibilityPolicy eligibility, SecureRandom random) {
        this.payouts = payouts;
        this.history = history;
        this.eligibility = eligibility;
        this.random = random;
    }

    /**
     * 같은 업무키의 기존 지급을 우선 반환한다. 신규 지급은 서버에서 자격과 금액을 확정해 선점한다.
     * DB 업무 UNIQUE로 경쟁을 결정하고 PROCESSING 마스터와 최초 이력을 TX1에서 함께 확정한다.
     */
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

    /**
     * 원래 TX1이 종료된 뒤 업무키와 최초 이력을 별도 읽기 트랜잭션에서 확인한다.
     * 업무키 충돌은 다른 후보의 선점을 인정하고, 커밋 불명확에서는 자기 후보 UUID의 저장 근거를 요구한다.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED, readOnly = true, timeout = 60)
    public PayoutClaimResult findRecordedClaim(PayoutClaimAttempt attempt, boolean duplicate) {
        return findPayout(attempt)
                .filter(payout -> duplicate || payout.getTranUuid().equals(attempt.candidateUuid()))
                .filter(this::hasInitialHistory)
                .map(payout -> PayoutClaimResult.from(EXISTING, payout))
                .orElseGet(() -> PayoutClaimResult.pending(attempt));
    }

    /** 고객·상품·KST 기간으로 동일 업무키의 커밋된 지급 마스터를 찾는다. */
    private Optional<EventPayout> findPayout(PayoutClaimAttempt attempt) {
        return payouts.findByCustomerNoAndEventProductIdAndPayoutPeriodKey(
                attempt.customerNo(), attempt.productId(), attempt.periodKey());
    }

    /** 현재 UUID에 대해 같은 업무 조건을 담은 시도번호 1, 상태순번 1의 PROCESSING 이력을 확인한다. */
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
