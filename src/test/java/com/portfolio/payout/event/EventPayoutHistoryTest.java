package com.portfolio.payout.event;

import com.portfolio.payout.event.domain.EventPayout;
import com.portfolio.payout.event.domain.EventPayoutHistory;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class EventPayoutHistoryTest {

    private EventPayout payout() {
        LocalDateTime now = LocalDateTime.now(Clock.systemUTC());
        EventPayout payout = new EventPayout(
                10L, 100L, "CUSTOMER01", "ONCE",
                "FUND01", "RECV01", UUID.randomUUID(),
                LocalDate.now(Clock.systemUTC()), 10_000L, now);
        // JPA가 생성해주는 PK를 단위 테스트에서만 흉내낸다.
        ReflectionTestUtils.setField(payout, "payoutId", 1000L);
        return payout;
    }

    private EventPayoutHistory history(EventPayout payout, int attemptNo, int tranSeq) {
        return EventPayoutHistory.fromPayout(
                payout, attemptNo, tranSeq, "PROCESSING", null, null,
                "CUSTOMER", "CUSTOMER01", LocalDateTime.now(Clock.systemUTC()));
    }

    @Test
    void copiesCurrentPayoutSnapshot() {
        EventPayout payout = payout();
        EventPayoutHistory history = history(payout, 1, 1);

        assertEquals(payout.getPayoutId(), history.getPayoutId());
        assertEquals(payout.getTranUuid(), history.getTranUuid());
        assertEquals(payout.getTranDate(), history.getTranDate());
        assertEquals(payout.getCustomerNo(), history.getCustomerNo());
        assertEquals(payout.getEventProductId(), history.getEventProductId());
        assertEquals(payout.getPayoutPeriodKey(), history.getPayoutPeriodKey());
        assertEquals(1, history.getAttemptNo());
        assertEquals(1, history.getTranSeq());
        assertEquals("PROCESSING", history.getTranStatus());
        assertEquals(history.getCreatedDatetime(), history.getUpdatedDatetime());
    }

    @Test
    void rejectsUnsavedPayout() {
        EventPayout unsaved = new EventPayout(
                10L, 100L, "CUSTOMER01", "ONCE",
                "FUND01", "RECV01", UUID.randomUUID(),
                LocalDate.now(Clock.systemUTC()), 10_000L,
                LocalDateTime.now(Clock.systemUTC()));
        assertThrows(IllegalArgumentException.class,
                () -> history(unsaved, 1, 1));
    }

    @Test
    void rejectsNonPositiveAttemptAndSequence() {
        EventPayout payout = payout();
        assertThrows(IllegalArgumentException.class, () -> history(payout, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> history(payout, 1, 0));
    }

    @Test
    void rejectsInvalidStatusAndProcessorType() {
        EventPayout payout = payout();
        LocalDateTime now = LocalDateTime.now(Clock.systemUTC());
        assertThrows(IllegalArgumentException.class, () ->
                EventPayoutHistory.fromPayout(payout, 1, 1, "UNKNOWN", null, null,
                        "CUSTOMER", "CUSTOMER01", now));
        assertThrows(IllegalArgumentException.class, () ->
                EventPayoutHistory.fromPayout(payout, 1, 1, "PROCESSING", null, null,
                        "ROBOT", "SERVICE01", now));
    }

    @Test
    void rejectsBlankProcessorId() {
        assertThrows(IllegalArgumentException.class, () ->
                EventPayoutHistory.fromPayout(payout(), 1, 1, "PROCESSING",
                        null, null, "CUSTOMER", "  ",
                        LocalDateTime.now(Clock.systemUTC())));
    }
}
