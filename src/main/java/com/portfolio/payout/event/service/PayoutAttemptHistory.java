package com.portfolio.payout.event.service;

import com.portfolio.payout.event.domain.EventPayout;
import com.portfolio.payout.event.domain.EventPayoutHistory;

import java.util.List;
import java.util.UUID;

final class PayoutAttemptHistory {

    /** 지급 이력 검증에 인스턴스 상태가 필요하지 않아 생성을 막는다. */
    private PayoutAttemptHistory() { }

    /** 현재 UUID의 최초 상태가 PROCESSING이고 모든 이력이 같은 시도와 업무키의 처리 중 상태인지 확인한다. */
    static boolean isProcessing(EventPayout payout, List<EventPayoutHistory> rows, Integer attemptNo) {
        return attemptNo != null && attemptNo > 0 && !rows.isEmpty()
                && isFirstProcessing(payout, rows.getFirst(), attemptNo)
                && rows.stream().allMatch(row -> "PROCESSING".equals(row.getTranStatus())
                        && row.getAttemptNo().equals(attemptNo) && payout.getTranUuid().equals(row.getTranUuid())
                        && matchesPayout(payout, row));
    }

    /** 커밋된 선점의 근거가 되는 순번 1의 PROCESSING 이력을 현재 마스터와 대조한다. */
    static boolean isFirstProcessing(EventPayout payout, EventPayoutHistory row, int attemptNo) {
        return row.getTranSeq() == 1 && row.getAttemptNo() == attemptNo
                && "PROCESSING".equals(row.getTranStatus()) && payout.getTranUuid().equals(row.getTranUuid())
                && matchesPayout(payout, row);
    }

    /**
     * 정렬된 한 UUID의 이력이 PROCESSING으로 시작해 기대 상태로 끝나는지 확인한다.
     * 상태 순번은 엄격히 증가해야 하며 중간 누락은 허용한다.
     */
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

    /** 지급 이력에 복사한 마스터 ID, 업무키, 업무일을 현재 마스터와 대조한다. */
    static boolean matchesPayout(EventPayout payout, EventPayoutHistory row) {
        return payout.getPayoutId().equals(row.getPayoutId()) && payout.getCustomerNo().equals(row.getCustomerNo())
                && payout.getEventProductId().equals(row.getEventProductId())
                && payout.getPayoutPeriodKey().equals(row.getPayoutPeriodKey())
                && payout.getTranDate().equals(row.getTranDate());
    }
}
