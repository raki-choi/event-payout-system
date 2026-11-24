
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

/**
 * MySQL 계좌원장에서 UUID 매핑, 조회 범위, 계좌·업무일자별 순번과 제약을 검증한다. 저장 후 flush는 테스트 트랜잭션 안에서 SQL을 실행하며 외부
 * 트랜잭션의 COMMIT을 확인하지 않는다.
 */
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

    /**
     * <p><strong>목적</strong> 계좌원장의 UUID와 출금 금액이 저장 후 재조회에서도 보존되는지 확인한다.</p>
     * <p><strong>검증 배경</strong> Java UUID와 MySQL BINARY(16)이 어긋나면 거래 대사에서 같은 건을 연결하기 어렵다.</p>
     * <p><strong>사전 조건</strong> 새 UUID와 -10,000원 출금 내역을 저장하고 영속성 컨텍스트를 비운다.</p>
     * <p><strong>기대 결과</strong> ID로 재조회한 UUID·금액과 JDBC로 읽은 UUID HEX가 원래 값과 일치한다.</p>
     * <p><strong>정합성 위험</strong> UUID 변환 또는 금액 부호가 달라지면 출금 내역을 누락하거나 입금처럼 해석할 수 있다.</p>
     */
    @Test
    void insertAndUuidMapping() {

        // Given. 입력 UUID와 음수 출금액은 같은 원장 행의 매핑 기준이다.
        UUID uuid = UUID.randomUUID();

        // When. 테스트 트랜잭션에 INSERT를 flush한다. clear 뒤 조회는 관리 중인 엔티티를 그대로 읽지 않는다.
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

        // Then. JPA 재조회 값과 JDBC HEX를 대조해 Java 표현과 BINARY(16)의 일치를 확인한다.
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

    /**
     * <p><strong>목적</strong> 계좌·날짜 조건 조회의 첫 Slice와 다음 페이지 표시를 확인한다.</p>
     * <p><strong>검증 배경</strong> 같은 업무일의 여러 거래를 안정적으로 정렬해야 조회 화면이나 대사에서 내역을 따라갈 수 있다.</p>
     * <p><strong>사전 조건</strong> 조회 대상 계좌에 이틀간 세 건, 같은 고객의 다른 계좌에 한 건을 넣고 페이지 크기를 2로 지정한다.</p>
     * <p><strong>기대 결과</strong> 첫 Slice는 두 건이며 순번 2, 1을 내림차순으로 반환하고 다음 페이지가 있다.</p>
     * <p><strong>정합성 위험</strong> 정렬이나 페이지 경계가 어긋나면 최근 원장 내역이 빠지거나 중복 노출될 수 있다.</p>
     */
    @Test
    void findByAccountAndDateRange() {

        // Given. 범위 안의 같은 계좌 3건에 다른 계좌 내역을 섞는다.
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

        // When. 대상 계좌의 이틀을 지정하고 거래일·순번 내림차순으로 첫 페이지를 요청한다.
        Slice<AccountEntry> result =
                repository.findByAccountNoAndTranDateBetween(
                        account1,
                        TRAN_DATE.minusDays(1),
                        TRAN_DATE,
                        pageable
                );

        // Then. 첫 페이지의 순번과 다음 페이지 표시가 기대 범위인지 확인한다.
        assertThat(result.getContent()).hasSize(2);
        assertThat(result.hasNext()).isTrue();

        assertThat(result.getContent())
                .extracting(AccountEntry::getTranSeq)
                .containsExactly(2, 1);
    }

    /**
     * <p><strong>목적</strong> 고객과 날짜로 그 고객의 여러 계좌 내역을 함께 조회하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 계좌 단위가 아닌 고객 단위 대사에서 타인 거래가 섞이지 않아야 한다.</p>
     * <p><strong>사전 조건</strong> 같은 날짜에 대상 고객 계좌 두 개와 다른 고객 계좌 한 개의 내역을 저장한다.</p>
     * <p><strong>기대 결과</strong> 대상 고객의 두 계좌 내역만 반환되고 다음 페이지는 없다.</p>
     * <p><strong>정합성 위험</strong> 필터가 깨지면 고객 거래가 누락되거나 타 고객 정보가 섞일 수 있다.</p>
     */
    @Test
    void findByCustomerAndDateRange() {

        // Given. 같은 날 대상 고객의 계좌 둘과 다른 고객의 계좌 하나에 거래를 배치한다.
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

        // When. 고객번호와 단일 업무일 범위를 조건으로 조회한다.
        Slice<AccountEntry> result =
                repository.findByCustomerNoAndTranDateBetween(
                        customer1,
                        TRAN_DATE,
                        TRAN_DATE,
                        pageable
                );

        // Then. 반환된 계좌번호를 대조해 타 고객 내역의 혼입을 확인한다.
        assertThat(result.getContent()).hasSize(2);
        assertThat(result.hasNext()).isFalse();

        assertThat(result.getContent())
                .extracting(AccountEntry::getAccountNo)
                .containsExactlyInAnyOrder(account1, account2);
    }

    /**
     * <p><strong>목적</strong> 하나의 UUID로 여러 계좌의 원장 행을 묶어 읽는지 검증한다.</p>
     * <p><strong>검증 배경</strong> 금융거래 한 건을 대사하려면 출금·수수료·입금 행을 같은 식별자로 찾아야 한다.</p>
     * <p><strong>사전 조건</strong> 같은 UUID의 DEBIT·FEE·CREDIT 세 건과 다른 UUID의 내역 한 건을 저장한다.</p>
     * <p><strong>기대 결과</strong> 대상 UUID의 세 건만 계좌·일자·순번 오름차순에 따라 DEBIT, FEE, CREDIT 순으로 조회된다.</p>
     * <p><strong>정합성 위험</strong> 잘못된 거래가 합쳐지거나 일부 행이 빠지면 자금 이동을 오판할 수 있다.</p>
     */
    @Test
    void findAllEntriesByTranUuid() {

        // Given. 공통 UUID를 사용하는 출금·수수료·입금과 다른 UUID의 원장 행을 준비한다.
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

        // When. 같은 UUID를 기준으로 계좌·거래일·순번 오름차순 조회를 수행한다.
        List<AccountEntry> result = repository
                .findByTranUuidOrderByAccountNoAscTranDateAscTranSeqAsc(
                        uuid
                );

        // Then. 타 UUID를 제외한 세 행이 기대 거래 유형 순서로 연결되는지 확인한다.
        assertThat(result).hasSize(3);

        assertThat(result)
                .extracting(AccountEntry::getTranType)
                .containsExactly("DEBIT", "FEE", "CREDIT");

        assertThat(result)
                .allMatch(e -> e.getTranUuid().equals(uuid));
    }

    /**
     * <p><strong>목적</strong> DB가 계좌·업무일자·거래순번 중복을 차단하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 계좌 원장의 순번은 거래 유형이나 UUID가 달라도 계좌와 업무일 안에서 유일해야 한다.</p>
     * <p><strong>사전 조건</strong> 같은 계좌·일자·순번으로 UUID와 유형이 다른 두 행을 순서대로 flush한다.</p>
     * <p><strong>기대 결과</strong> 두 번째 INSERT가 무결성 예외로 거부된다.</p>
     * <p><strong>정합성 위험</strong> 중복 순번이 남으면 원장의 순서와 대사 기준이 모호해질 수 있다.</p>
     */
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

    /**
     * <p><strong>목적</strong> 실제 계좌를 참조하지 않는 계좌원장 행의 저장을 거부하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 계좌원장 행은 소속 계좌를 찾아 잔액과 대사할 수 있어야 한다.</p>
     * <p><strong>사전 조건</strong> 등록되지 않은 계좌번호를 참조하는 입금 행을 flush한다.</p>
     * <p><strong>기대 결과</strong> 외래 키 위반으로 무결성 예외가 발생한다.</p>
     * <p><strong>정합성 위험</strong> 계좌 없는 원장 행은 고객 계좌로 귀속하거나 잔액과 대사할 수 없다.</p>
     */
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

    /**
     * <p><strong>목적</strong> 계좌·업무일자 그룹의 최댓값과 다음 순번 산식의 기본값을 검증한다.</p>
     * <p><strong>검증 배경</strong> 번호 발급은 내역이 없는 그룹과 이미 발급한 그룹을 구분해야 한다.</p>
     * <p><strong>사전 조건</strong> 빈 그룹에서 MAX를 읽고 같은 계좌와 날짜에 순번 1과 2를 flush한다.</p>
     * <p><strong>기대 결과</strong> 조회값은 처음 0, 이후 2이며 계산한 다음 순번은 3이다.</p>
     * <p><strong>정합성 위험</strong> 초깃값이나 최댓값이 틀리면 이미 발급한 순번이 재사용될 수 있다. 동시 채번은 별도 테스트가 검증한다.</p>
     */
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

    /**
     * <p><strong>목적</strong> 테스트 트랜잭션 안에서 비관적 잠금 조회가 대상 계좌를 반환하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 계좌 갱신 전 대상 행을 올바르게 읽어야 잠금 순서를 적용할 수 있다.</p>
     * <p><strong>사전 조건</strong> 존재하는 계좌번호로 FOR UPDATE 조회 메서드를 호출한다.</p>
     * <p><strong>기대 결과</strong> 조회된 계좌번호가 대상과 일치한다.</p>
     * <p><strong>정합성 위험</strong> 다른 행을 읽으면 필요한 계좌를 보호하지 못할 수 있다. 경합 시 대기 여부는 별도 거래 테스트에서 확인한다.</p>
     */
    @Test
    void findAccountForUpdateTest() {

        Account account = accountRepository
                .findByAccountNoForUpdate(account1)
                .orElseThrow();

        assertThat(account.getAccountNo())
                .isEqualTo(account1);
    }

}
