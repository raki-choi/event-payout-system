
package com.portfolio.payout.event;

import com.portfolio.payout.event.domain.EventMain;
import com.portfolio.payout.event.repository.EventMainRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@Transactional
class EventMainRepositoryIntegrationTest {

    @Autowired
    private EventMainRepository eventMainRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Long eventId;
    private String accountNo;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String customerNo = "TEST" + suffix;
        accountNo = "ACCT" + suffix;

        jdbcTemplate.update("""
            INSERT INTO customers (
                customer_no, join_date, status, created_datetime, updated_datetime
            ) VALUES (?, CURRENT_DATE(), 'ACTIVE', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
            """, customerNo);

        jdbcTemplate.update("""
            INSERT INTO accounts (
                account_no, customer_no, account_open_date, account_type,
                status, balance, created_datetime, updated_datetime
            ) VALUES (?, ?, CURRENT_DATE(), 'GENERAL', 'ACTIVE', 1000000,
                      UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
            """, accountNo, customerNo);

        jdbcTemplate.update("""
            INSERT INTO event_main (
                event_dept_code, event_type, event_year, event_name, event_status,
                event_start_datetime, event_end_datetime, event_account, event_amount,
                created_datetime, updated_datetime
            ) VALUES (
                'MKT001', 'REWARD', 2026, '이벤트 지급 테스트', 'ACTIVE',
                '2026-11-01 00:00:00', '2026-12-31 23:59:59', ?, 500000,
                UTC_TIMESTAMP(6), UTC_TIMESTAMP(6)
            )
            """, accountNo);

        eventId = jdbcTemplate.queryForObject(
                "SELECT event_id FROM event_main WHERE event_account = ?", Long.class, accountNo);
    }

    @Test
    void findById() {
        EventMain event = eventMainRepository.findById(eventId).orElseThrow();

        assertEquals(eventId, event.getEventId());
        assertEquals("MKT001", event.getEventDeptCode());
        assertEquals(2026, event.getEventYear());
        assertEquals("REWARD", event.getEventType());
        assertEquals("ACTIVE", event.getEventStatus());
        assertEquals(accountNo, event.getEventAccount());
        assertEquals(500000L, event.getEventAmount());
    }

    @Test
    void findByCompositeConditions() {
        List<EventMain> events = eventMainRepository
                .findByEventDeptCodeAndEventTypeAndEventYearAndEventStatus(
                        "MKT001", "REWARD", 2026, "ACTIVE");

        assertTrue(events.stream().anyMatch(event -> eventId.equals(event.getEventId())));
    }

    @Test
    void findByEventAccount() {
        List<EventMain> events = eventMainRepository.findByEventAccount(accountNo);

        assertEquals(1, events.size());
        assertEquals(eventId, events.get(0).getEventId());
    }

}
