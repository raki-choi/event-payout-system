package com.portfolio.payout.event.service;

import com.portfolio.payout.event.domain.EventPayout;
import com.portfolio.payout.event.domain.EventPayoutHistory;

import java.util.List;
import java.util.UUID;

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

    static boolean hasStatus(EventPayout payout, List<EventPayoutHistory> rows, UUID uuid, String status) {
        if (rows.isEmpty() || rows.getFirst().getTranSeq() != 1
                || !"PROCESSING".equals(rows.getFirst().getTranStatus())) {
            return false;
        }

        int previousSequence = 0;
        for (int index = 0; index < rows.size(); index++) {
            var row = rows.get(index);
            int sequence = row.getTranSeq();
            String expectedStatus = index == rows.size() - 1 ? status : "PROCESSING";
            if (sequence <= previousSequence || !expectedStatus.equals(row.getTranStatus())
                    || !uuid.equals(row.getTranUuid()) || !matchesPayout(payout, row)) {
                return false;
            }
            previousSequence = sequence;
        }
        return true;
    }

    static boolean matchesPayout(EventPayout payout, EventPayoutHistory row) {
        return payout.getPayoutId().equals(row.getPayoutId()) && payout.getCustomerNo().equals(row.getCustomerNo())
                && payout.getEventProductId().equals(row.getEventProductId())
                && payout.getPayoutPeriodKey().equals(row.getPayoutPeriodKey())
                && payout.getTranDate().equals(row.getTranDate());
    }
}
