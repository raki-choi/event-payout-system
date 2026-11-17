
package com.portfolio.payout.deposit.repository;

import com.portfolio.payout.deposit.domain.Account;
import com.portfolio.payout.deposit.domain.AccountEntry;
import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.Sort;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.sql.Date;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@ActiveProfiles("local")
class AccountEntryRepositoryIntegrationTest {

    private static final LocalDate TRAN_DATE =
            LocalDate.of(2026, 11, 16);

    @Autowired
    private AccountRepository accountRepository;

    @Autowired
    private AccountEntryRepository repository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private EntityManager entityManager;

    private String customer1;
    private String customer2;

    private String account1;
    private String account2;
    private String account3;

    @BeforeEach
    void setUp() {

        String suffix = UUID.randomUUID()
                .toString()
                .substring(0, 8);

        customer1 = "TC1" + suffix;
        customer2 = "TC2" + suffix;

        account1 = "TA1" + suffix;
        account2 = "TA2" + suffix;
        account3 = "TA3" + suffix;

        insertCustomer(customer1);
        insertCustomer(customer2);

        insertAccount(account1, customer1);
        insertAccount(account2, customer1);
        insertAccount(account3, customer2);
    }

    private void insertCustomer(String customerNo) {

        jdbcTemplate.update("""
            INSERT INTO customers (
                customer_no,
                join_date,
                status,
                created_datetime,
                updated_datetime
            )
            VALUES (
                ?, ?, 'ACTIVE',
                UTC_TIMESTAMP(6),
                UTC_TIMESTAMP(6)
            )
            """,
                customerNo,
                Date.valueOf(TRAN_DATE)
        );
    }

    private void insertAccount(
            String accountNo,
            String customerNo
    ) {

        jdbcTemplate.update("""
            INSERT INTO accounts (
                account_no,
                customer_no,
                account_open_date,
                account_type,
                status,
                balance,
                created_datetime,
                updated_datetime
            )
            VALUES (
                ?, ?, ?,
                'DEPOSIT', 'ACTIVE', 1000000,
                UTC_TIMESTAMP(6),
                UTC_TIMESTAMP(6)
            )
            """,
                accountNo,
                customerNo,
                Date.valueOf(TRAN_DATE)
        );
    }

    private AccountEntry entry(
            String accountNo,
            String customerNo,
            LocalDate tranDate,
            int tranSeq,
            String tranType,
            long tranAmount,
            UUID tranUuid
    ) {

        return new AccountEntry(
                accountNo,
                tranDate,
                tranSeq,
                tranType,
                tranAmount,
                customerNo,
                tranUuid,
                LocalDateTime.now(ZoneOffset.UTC)
        );
    }

    // Test 1. INSERT 및 UUID BINARY(16) 매핑
    @Test
    void insertAndUuidMapping() {

        UUID uuid = UUID.randomUUID();

        AccountEntry saved = repository.saveAndFlush(
                entry(
                        account1, customer1,
                        TRAN_DATE, 1,
                        "DEBIT", -10000L, uuid
                )
        );

        assertThat(saved.getEntryId()).isNotNull();

        entityManager.clear();

        AccountEntry found = repository
                .findById(saved.getEntryId())
                .orElseThrow();

        assertThat(found.getTranUuid()).isEqualTo(uuid);
        assertThat(found.getTranAmount()).isEqualTo(-10000L);

        String hex = jdbcTemplate.queryForObject(
                """
                SELECT HEX(tran_uuid)
                FROM account_entries
                WHERE entry_id = ?
                """,
                String.class,
                saved.getEntryId()
        );

        String expectedHex = uuid.toString()
                .replace("-", "")
                .toUpperCase(Locale.ROOT);

        assertThat(hex).isEqualTo(expectedHex);
    }

    // Test 2. 계좌별 거래기간 조회
    @Test
    void findByAccountAndDateRange() {

        repository.saveAndFlush(entry(
                account1, customer1,
                TRAN_DATE.minusDays(1), 1,
                "DEBIT", -1000L, UUID.randomUUID()
        ));

        repository.saveAndFlush(entry(
                account1, customer1,
                TRAN_DATE, 1,
                "CREDIT", 2000L, UUID.randomUUID()
        ));

        repository.saveAndFlush(entry(
                account1, customer1,
                TRAN_DATE, 2,
                "DEBIT", -500L, UUID.randomUUID()
        ));

        repository.saveAndFlush(entry(
                account2, customer1,
                TRAN_DATE, 1,
                "CREDIT", 500L, UUID.randomUUID()
        ));

        Pageable pageable = PageRequest.of(
                0,
                2,
                Sort.by(
                        Sort.Order.desc("tranDate"),
                        Sort.Order.desc("tranSeq")
                )
        );

        Slice<AccountEntry> result =
                repository.findByAccountNoAndTranDateBetween(
                        account1,
                        TRAN_DATE.minusDays(1),
                        TRAN_DATE,
                        pageable
                );

        assertThat(result.getContent()).hasSize(2);
        assertThat(result.hasNext()).isTrue();

        assertThat(result.getContent())
                .extracting(AccountEntry::getTranSeq)
                .containsExactly(2, 1);
    }

    // Test 3. 고객별 거래기간 조회
    @Test
    void findByCustomerAndDateRange() {

        repository.saveAndFlush(entry(
                account1, customer1,
                TRAN_DATE, 1,
                "DEBIT", -1000L, UUID.randomUUID()
        ));

        repository.saveAndFlush(entry(
                account2, customer1,
                TRAN_DATE, 1,
                "CREDIT", 1000L, UUID.randomUUID()
        ));

        repository.saveAndFlush(entry(
                account3, customer2,
                TRAN_DATE, 1,
                "CREDIT", 3000L, UUID.randomUUID()
        ));

        Pageable pageable = PageRequest.of(
                0, 10,
                Sort.by(
                        Sort.Order.desc("tranDate"),
                        Sort.Order.desc("accountNo"),
                        Sort.Order.desc("entryId")
                )
        );

        Slice<AccountEntry> result =
                repository.findByCustomerNoAndTranDateBetween(
                        customer1,
                        TRAN_DATE,
                        TRAN_DATE,
                        pageable
                );

        assertThat(result.getContent()).hasSize(2);
        assertThat(result.hasNext()).isFalse();

        assertThat(result.getContent())
                .extracting(AccountEntry::getAccountNo)
                .containsExactlyInAnyOrder(account1, account2);
    }

    // Test 4. 동일 UUID의 복수 거래내역 조회
    @Test
    void findAllEntriesByTranUuid() {

        UUID uuid = UUID.randomUUID();

        repository.saveAndFlush(entry(
                account1, customer1,
                TRAN_DATE, 1,
                "DEBIT", -10000L, uuid
        ));

        repository.saveAndFlush(entry(
                account1, customer1,
                TRAN_DATE, 2,
                "FEE", -500L, uuid
        ));

        repository.saveAndFlush(entry(
                account2, customer1,
                TRAN_DATE, 1,
                "CREDIT", 10000L, uuid
        ));

        repository.saveAndFlush(entry(
                account1, customer1,
                TRAN_DATE, 3,
                "CREDIT", 1000L, UUID.randomUUID()
        ));

        List<AccountEntry> result = repository
                .findByTranUuidOrderByAccountNoAscTranDateAscTranSeqAsc(
                        uuid
                );

        assertThat(result).hasSize(3);

        assertThat(result)
                .extracting(AccountEntry::getTranType)
                .containsExactly("DEBIT", "FEE", "CREDIT");

        assertThat(result)
                .allMatch(e -> e.getTranUuid().equals(uuid));
    }

    // Test 5. UNIQUE 제약 검증
    @Test
    void rejectDuplicateAccountDateSequence() {

        repository.saveAndFlush(entry(
                account1, customer1,
                TRAN_DATE, 1,
                "DEBIT", -10000L, UUID.randomUUID()
        ));

        assertThatThrownBy(() ->
                repository.saveAndFlush(entry(
                        account1, customer1,
                        TRAN_DATE, 1,
                        "CREDIT", 10000L, UUID.randomUUID()
                ))
        ).isInstanceOf(DataIntegrityViolationException.class);
    }

    // Test 6. FK 제약 검증
    @Test
    void rejectNonexistentAccount() {

        assertThatThrownBy(() ->
                repository.saveAndFlush(entry(
                        "MISSING-" + UUID.randomUUID()
                                .toString().substring(0, 8),
                        customer1,
                        TRAN_DATE, 1,
                        "CREDIT", 10000L, UUID.randomUUID()
                ))
        ).isInstanceOf(DataIntegrityViolationException.class);
    }

    // Test 7. 최대 TRAN_SEQ 조회 테스트
    @Test
    void findMaxTranSeqTest() {

        // 거래내역이 없으면 0
        Integer initialMax =
                repository.findMaxTranSeq(
                        account1, TRAN_DATE
                );

        assertThat(initialMax).isZero();

        // 동일 계좌, 동일 업무일자
        repository.saveAndFlush(entry(
                account1, customer1,
                TRAN_DATE, 1,
                "DEBIT", -1000L, UUID.randomUUID()
        ));

        repository.saveAndFlush(entry(
                account1, customer1,
                TRAN_DATE, 2,
                "CREDIT", 2000L, UUID.randomUUID()
        ));

        Integer maxSeq =
                repository.findMaxTranSeq(
                        account1, TRAN_DATE
                );

        assertThat(maxSeq).isEqualTo(2);

        // 다음 거래순번
        int nextSeq = Math.addExact(maxSeq, 1);

        assertThat(nextSeq).isEqualTo(3);
    }

    // Test 8. Account FOR UPDATE 테스트
    @Test
    void findAccountForUpdateTest() {

        Account account = accountRepository
                .findByAccountNoForUpdate(account1)
                .orElseThrow();

        assertThat(account.getAccountNo())
                .isEqualTo(account1);
    }

}
