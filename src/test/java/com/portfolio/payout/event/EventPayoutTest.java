package com.portfolio.payout.event;

import com.portfolio.payout.event.domain.EventPayout;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class EventPayoutTest {
    private final UUID uuid = UUID.randomUUID();
    private final LocalDate tranDate = LocalDate.of(2026, 11, 22);
    private final LocalDateTime now = LocalDateTime.of(2026, 11, 22, 9, 0);

    private EventPayout create(long amount, String from, String to) {
        return new EventPayout(
                1L, 10L, "CUS001", "ONCE", from, to,
                uuid, tranDate, amount, now
        );
    }

    @Test
    void initialStateIsProcessing() {
        EventPayout payout = create(50_000L, "FUND001", "RECV001");

        assertEquals("PROCESSING", payout.getPayoutStatus());
        assertEquals(uuid, payout.getTranUuid());
        assertEquals(50_000L, payout.getPayoutAmount());
        assertEquals(now, payout.getProcessingStartedDatetime());
        assertNull(payout.getCompletedDatetime());
    }

    @Test
    void rejectNonPositiveAmount() {
        assertThrows(IllegalArgumentException.class,
                () -> create(0, "FUND001", "RECV001"));
        assertThrows(IllegalArgumentException.class,
                () -> create(-100, "FUND001", "RECV001"));
    }

    @Test
    void rejectSameDebitAndCreditAccount() {
        assertThrows(IllegalArgumentException.class,
                () -> create(50_000, "SAME001", "SAME001"));
    }

    @Test
    void rejectEmptyPeriodKey() {
        assertThrows(IllegalArgumentException.class,
                () -> new EventPayout(1L, 10L, "CUS001", " ",
                        "FUND001", "RECV001", uuid, tranDate, 50_000L, now));
    }
}
