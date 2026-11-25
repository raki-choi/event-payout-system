package com.portfolio.payout.event.service;

import com.portfolio.payout.event.domain.EventPayout;
import com.portfolio.payout.event.domain.EventPayoutHistory;

import java.util.List;

final class PayoutAttemptHistory {

    private PayoutAttemptHistory() { }

    static boolean isProcessing(EventPayout payout, List<EventPayoutHistory> rows, Integer attemptNo) {
        return attemptNo != null && attemptNo > 0 && !rows.isEmpty()
                && isFirstProcessing(payout, rows.getFirst(), attemptNo)
                && rows.stream().allMatch(row -> "PROCESSING".equals(row.getTranStatus())
                        && row.getAttemptNo().equals(attemptNo) && payout.getTranUuid().equals(row.getTranUuid())
                        && matchesPayout(payout, row));
    }

    static boolean isFirstProcessing(EventPayout payout, EventPayoutHistory row, int attemptNo) {
        return row.getTranSeq() == 1 && row.getAttemptNo() == attemptNo
                && "PROCESSING".equals(row.getTranStatus()) && payout.getTranUuid().equals(row.getTranUuid())
                && matchesPayout(payout, row);
    }

    static boolean matchesPayout(EventPayout payout, EventPayoutHistory row) {
        return payout.getPayoutId().equals(row.getPayoutId()) && payout.getCustomerNo().equals(row.getCustomerNo())
                && payout.getEventProductId().equals(row.getEventProductId())
                && payout.getPayoutPeriodKey().equals(row.getPayoutPeriodKey())
                && payout.getTranDate().equals(row.getTranDate());
    }
}
