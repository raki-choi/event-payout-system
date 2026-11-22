package com.portfolio.payout.event;

import com.portfolio.payout.event.domain.EventPayout;
import com.portfolio.payout.event.domain.EventProduct;
import com.portfolio.payout.event.repository.EventPayoutRepository;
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
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@Transactional
class EventPayoutRepositoryIntegrationTest {

    @Autowired private EventPayoutRepository repository;
    @Autowired private EventProductRepository productRepository;
    @Autowired private JdbcTemplate jdbcTemplate;

    private String fundingCustomerNo;
    private String payoutCustomerNo;
    private String fundingAccountNo;
    private String payoutAccountNo;
    private Long eventId;
    private Long productId;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        fundingCustomerNo = "F" + suffix;
        payoutCustomerNo = "C" + suffix;
        fundingAccountNo = "FUND" + suffix;
        payoutAccountNo = "RECV" + suffix;

        insertCustomer(fundingCustomerNo);
        insertCustomer(payoutCustomerNo);
        insertAccount(fundingAccountNo, fundingCustomerNo);
        insertAccount(payoutAccountNo, payoutCustomerNo);
        eventId = insertEvent();

        productId = productRepository.saveAndFlush(new EventProduct(
                eventId, "ITEM01", "지급 상품", "ACTIVE", "ONCE", 100_000L,
                LocalDateTime.now(Clock.systemUTC())
        )).getEventProductId();
    }

    private void insertCustomer(String customerNo) {
        jdbcTemplate.update("""
                INSERT INTO customers (
                    customer_no, join_date, status, created_datetime, updated_datetime
                ) VALUES (?, CURRENT_DATE(), 'ACTIVE', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, customerNo);
    }

    private void insertAccount(String accountNo, String customerNo) {
        jdbcTemplate.update("""
                INSERT INTO accounts (
                    account_no, customer_no, account_open_date, account_type,
                    status, balance, created_datetime, updated_datetime
                ) VALUES (?, ?, CURRENT_DATE(), 'GENERAL', 'ACTIVE', 1000000,
                          UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, accountNo, customerNo);
    }

    private Long insertEvent() {
        KeyHolder holder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            var ps = connection.prepareStatement("""
                    INSERT INTO event_main (
                        event_dept_code, event_type, event_year, event_name, event_status,
                        event_start_datetime, event_end_datetime, event_account, event_amount,
                        created_datetime, updated_datetime
                    ) VALUES ('DEPT01', 'REWARD', 2026, '지급 테스트', 'ACTIVE',
                              UTC_TIMESTAMP(6), DATE_ADD(UTC_TIMESTAMP(6), INTERVAL 1 DAY),
                              ?, 5000000, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, fundingAccountNo);
            return ps;
        }, holder);
        return Objects.requireNonNull(holder.getKey()).longValue();
    }

    private EventPayout newPayout(Long parentEventId, String customer, UUID uuid) {
        return newPayout(parentEventId, customer, payoutAccountNo, uuid);
    }

    private EventPayout newPayout(
            Long parentEventId, String customer, String creditAccountNo, UUID uuid) {
        return new EventPayout(
                parentEventId, productId, customer, "ONCE",
                fundingAccountNo, creditAccountNo, uuid,
                LocalDate.now(Clock.systemUTC()), 50_000L,
                LocalDateTime.now(Clock.systemUTC())
        );
    }

    @Test
    void saveAndFindByBusinessKey() {
        UUID uuid = UUID.randomUUID();
        EventPayout saved = repository.saveAndFlush(newPayout(eventId, payoutCustomerNo, uuid));

        EventPayout found = repository
                .findByCustomerNoAndEventProductIdAndPayoutPeriodKey(
                        payoutCustomerNo, productId, "ONCE")
                .orElseThrow();

        assertEquals(saved.getPayoutId(), found.getPayoutId());
        assertEquals("PROCESSING", found.getPayoutStatus());
        assertEquals(50_000L, found.getPayoutAmount());
        assertEquals(uuid, found.getTranUuid());
        assertNull(found.getCompletedDatetime());

        // MySQL BINARY(16) <-> java.util.UUID 호환 확인
        String storedHex = jdbcTemplate.queryForObject(
                "SELECT HEX(tran_uuid) FROM events_payouts WHERE payout_id = ?",
                String.class, saved.getPayoutId());
        assertEquals(uuid.toString().replace("-", "").toUpperCase(Locale.ROOT), storedHex);
    }

    @Test
    void rejectDuplicateBusinessKeyEvenWithDifferentUuid() {
        repository.saveAndFlush(newPayout(eventId, payoutCustomerNo, UUID.randomUUID()));

        assertThrows(DataIntegrityViolationException.class,
                () -> repository.saveAndFlush(
                        newPayout(eventId, payoutCustomerNo, UUID.randomUUID())));
    }

    @Test
    void allowDifferentCustomerForSameProductAndPeriod() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String otherCustomerNo = "C" + suffix;
        String otherCreditAccountNo = "RECV" + suffix;
        insertCustomer(otherCustomerNo);
        insertAccount(otherCreditAccountNo, otherCustomerNo);

        repository.saveAndFlush(newPayout(eventId, payoutCustomerNo, UUID.randomUUID()));
        repository.saveAndFlush(newPayout(
                eventId, otherCustomerNo, otherCreditAccountNo, UUID.randomUUID()));

        assertTrue(repository.findByCustomerNoAndEventProductIdAndPayoutPeriodKey(
                payoutCustomerNo, productId, "ONCE").isPresent());
        assertTrue(repository.findByCustomerNoAndEventProductIdAndPayoutPeriodKey(
                otherCustomerNo, productId, "ONCE").isPresent());
    }

    @Test
    void rejectMismatchedEventAndProductCompositeForeignKey() {
        Long otherEventId = insertEvent();
        assertThrows(DataIntegrityViolationException.class,
                () -> repository.saveAndFlush(
                        newPayout(otherEventId, payoutCustomerNo, UUID.randomUUID())));
    }

    @Test
    void rejectInvalidPayoutStatusByDatabaseCheck() {
        DataAccessException error = assertThrows(DataAccessException.class,
                () -> jdbcTemplate.update("""
                        INSERT INTO events_payouts (
                            event_id, event_product_id, customer_no, payout_period_key,
                            debit_account_no, credit_account_no, tran_uuid, tran_date,
                            payout_amount, payout_status, processing_started_datetime,
                            created_datetime, updated_datetime
                        ) VALUES (?, ?, ?, 'ONCE', ?, ?, UNHEX(REPLACE(UUID(), '-', '')),
                                  CURRENT_DATE(), 50000, 'UNKNOWN', UTC_TIMESTAMP(6),
                                  UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                        """, eventId, productId, payoutCustomerNo,
                        fundingAccountNo, payoutAccountNo));

        SQLException sql = assertInstanceOf(
                SQLException.class, error.getMostSpecificCause());
        assertEquals(3819, sql.getErrorCode());
    }

    @Test
    void findByIdForUpdateInsideTransaction() {
        EventPayout saved = repository.saveAndFlush(
                newPayout(eventId, payoutCustomerNo, UUID.randomUUID()));
        assertTrue(repository.findByIdForUpdate(saved.getPayoutId()).isPresent());
    }
}
