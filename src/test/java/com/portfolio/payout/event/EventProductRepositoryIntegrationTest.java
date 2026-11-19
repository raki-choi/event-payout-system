package com.portfolio.payout.event;

import com.portfolio.payout.event.domain.EventProduct;
import com.portfolio.payout.event.repository.EventProductRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.transaction.annotation.Transactional;

import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@Transactional
class EventProductRepositoryIntegrationTest {

    @Autowired
    private EventProductRepository repository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Long eventId;
    private String accountNo;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString()
                .replace("-", "")
                .substring(0, 12);

        String customerNo = "CUS" + suffix;
        accountNo = "ACC" + suffix;

        jdbcTemplate.update("""
                INSERT INTO customers (
                    customer_no, join_date, status,
                    created_datetime, updated_datetime
                )
                VALUES (?, CURRENT_DATE(), 'ACTIVE',
                        UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, customerNo);

        jdbcTemplate.update("""
                INSERT INTO accounts (
                    account_no, customer_no, account_open_date,
                    account_type, status, balance,
                    created_datetime, updated_datetime
                )
                VALUES (?, ?, CURRENT_DATE(),
                        'GENERAL', 'ACTIVE', 100000,
                        UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, accountNo, customerNo);

        eventId = insertEvent();
    }

    private Long insertEvent() {
        KeyHolder keyHolder = new GeneratedKeyHolder();

        jdbcTemplate.update(connection -> {
            var statement = connection.prepareStatement("""
                    INSERT INTO event_main (
                        event_dept_code, event_type, event_year,
                        event_name, event_status,
                        event_start_datetime, event_end_datetime,
                        event_account, event_amount,
                        created_datetime, updated_datetime
                    )
                    VALUES (
                        'DEPT01', 'REWARD', 2026,
                        '테스트 이벤트', 'ACTIVE',
                        UTC_TIMESTAMP(6),
                        DATE_ADD(UTC_TIMESTAMP(6), INTERVAL 1 DAY),
                        ?, 1000000,
                        UTC_TIMESTAMP(6), UTC_TIMESTAMP(6)
                    )
                    """, Statement.RETURN_GENERATED_KEYS);

            statement.setString(1, accountNo);
            return statement;
        }, keyHolder);

        return Objects.requireNonNull(keyHolder.getKey()).longValue();
    }

    private EventProduct product(Long parentEventId, String code) {
        return new EventProduct(
                parentEventId,
                code,
                "테스트 상품",
                "ACTIVE",
                "ONCE",
                50_000L,
                LocalDateTime.now(Clock.systemUTC())
        );
    }

    @Test
    void saveAndFindProduct() {
        EventProduct saved = repository.saveAndFlush(
                product(eventId, "P001")
        );

        EventProduct found = repository
                .findByEventIdAndProductCode(eventId, "P001")
                .orElseThrow();

        assertEquals(saved.getEventProductId(), found.getEventProductId());
        assertEquals(50_000L, found.getPayoutMaxAmount());
        assertEquals("ONCE", found.getPayoutCycle());
    }

    @Test
    void rejectDuplicateProductCodeInSameEvent() {
        repository.saveAndFlush(product(eventId, "P001"));

        assertThrows(DataIntegrityViolationException.class, () ->
                repository.saveAndFlush(product(eventId, "P001"))
        );
    }

    @Test
    void allowSameProductCodeInDifferentEvents() {
        Long otherEventId = insertEvent();

        repository.saveAndFlush(product(eventId, "P001"));
        repository.saveAndFlush(product(otherEventId, "P001"));

        assertTrue(repository
                .findByEventIdAndProductCode(eventId, "P001")
                .isPresent());

        assertTrue(repository
                .findByEventIdAndProductCode(otherEventId, "P001")
                .isPresent());
    }

    @Test
    void rejectZeroPayoutMaxAmount() {
        assertThrows(IllegalArgumentException.class, () ->
                new EventProduct(
                        eventId, "P001", "테스트 상품",
                        "ACTIVE", "ONCE", 0L,
                        LocalDateTime.now(Clock.systemUTC())
                )
        );

        //테이블 제약조건으로 인한 테스트 오류
        //CHECK (payout_max_amount > 0)
//        assertThrows(DataIntegrityViolationException.class, () ->
//                jdbcTemplate.update("""
//                        INSERT INTO event_products (
//                            event_id, product_code, product_name,
//                            product_status, payout_cycle,
//                            payout_max_amount,
//                            created_datetime, updated_datetime
//                        )
//                        VALUES (?, 'ZERO', '상한액 오류 상품',
//                                'ACTIVE', 'ONCE', 0,
//                                UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
//                        """, eventId)
//        );

        DataAccessException exception = assertThrows(
                DataAccessException.class,
                () -> jdbcTemplate.update("""
                INSERT INTO event_products (
                    event_id, product_code, product_name,
                    product_status, payout_cycle,
                    payout_max_amount,
                    created_datetime, updated_datetime
                )
                VALUES (?, 'ZERO', '상한액 오류 상품',
                        'ACTIVE', 'ONCE', 0,
                        UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, eventId)
        );

        SQLException sqlException = assertInstanceOf(
                SQLException.class,
                exception.getMostSpecificCause()
        );

        assertEquals(3819, sqlException.getErrorCode());
        assertEquals("HY000", sqlException.getSQLState());
    }
}