
package com.portfolio.payout.deposit.service;

import com.portfolio.payout.deposit.repository.AccountRepository;
import com.portfolio.payout.deposit.repository.AccountEntryRepository;
import com.portfolio.payout.testsupport.CommittedFixtures;
import com.portfolio.payout.testsupport.IsolatedMysqlTest;
import com.portfolio.payout.testsupport.TestMysql;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Date;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;

import java.sql.SQLException;

import static com.portfolio.payout.deposit.service.TransferConflictException.Reason.DUPLICATE_ACCOUNT_SEQUENCE;
import static com.portfolio.payout.deposit.service.TransferConflictException.Reason.DUPLICATE_UUID;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.doAnswer;

/**
 * MySQL에서 기존 수신 이체의 잔액·계좌원장 원자성, UUID 중복 거부, 계좌 잠금과 동시 순번을 검증한다. 데드락 항목은 SQL 잠금 동작 자체를
 * 관찰한다.
 */
@IsolatedMysqlTest
@SpringBootTest
class DepositTransferServiceIntegrationTest {

    private static final LocalDate TRAN_DATE =
            LocalDate.of(2026, 11, 17);

    @Autowired
    private DepositTransferService transferService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private AccountRepository accounts;

    @MockitoSpyBean
    private AccountEntryRepository entries;

    @PersistenceContext
    private EntityManager entityManager;

    @Autowired
    private TestMysql testMysql;

    private String customerNo;
    private String fromAccountNo;
    private String toAccountNo;

    private CommittedFixtures fixtures;

    @BeforeEach
    void setUp() {

        String suffix = UUID.randomUUID()
                .toString()
                .replace("-", "")
                .substring(0, 12);

        customerNo = "T5C" + suffix;
        fromAccountNo = "T5A" + suffix;
        toAccountNo = "T5B" + suffix;

        fixtures = new CommittedFixtures(jdbcTemplate);
        fixtures.create(() -> {
            jdbcTemplate.update("""
                INSERT INTO customers (
                    customer_no, join_date, status,
                    created_datetime, updated_datetime
                )
                VALUES (
                    ?, ?, 'ACTIVE',
                    UTC_TIMESTAMP(6), UTC_TIMESTAMP(6)
                )
                """,
                    customerNo,
                    Date.valueOf(TRAN_DATE)
            );

            insertAccount(fromAccountNo, 100_000L);
            insertAccount(toAccountNo, 50_000L);
            return new CommittedFixtures.Owner(customerNo);
        });
    }

    private void insertAccount(
            String accountNo,
            long balance
    ) {
        jdbcTemplate.update("""
            INSERT INTO accounts (
                account_no, customer_no,
                account_open_date, account_type,
                status, balance,
                created_datetime, updated_datetime
            )
            VALUES (
                ?, ?, ?, 'DEPOSIT',
                'ACTIVE', ?,
                UTC_TIMESTAMP(6), UTC_TIMESTAMP(6)
            )
            """,
                accountNo,
                customerNo,
                Date.valueOf(TRAN_DATE),
                balance
        );
        fixtures.accountInserted(accountNo);
    }

    @AfterEach
    void tearDown() {
        if (fixtures != null) {
            fixtures.clean();
        }
    }

    private TransferCommand command(
            UUID uuid,
            long amount
    ) {
        return new TransferCommand(
                fromAccountNo,
                toAccountNo,
                amount,
                uuid,
                TRAN_DATE
        );
    }

    private long balanceOf(String accountNo) {
        return jdbcTemplate.queryForObject(
                """
                SELECT balance
                FROM accounts
                WHERE account_no = ?
                """,
                Long.class,
                accountNo
        );
    }

    private long entryCount() {
        return jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM account_entries
                WHERE account_no IN (?, ?)
                """,
                Long.class,
                fromAccountNo, toAccountNo
        );
    }

    /**
     * 상위 TX가 출금 또는 수취계좌를 선조회한 뒤 독립 TX가 같은 계좌를 갱신하면
     * 오래된 잔액으로 이체하지 않는다. 호출자가 낙관적 잠금 예외를 잡아도 상위 TX가 롤백되어야 한다.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rejectsStaleDebitOrCreditInParticipatingTransaction(boolean staleDebit) {
        String a = addAccount("-A", 100);
        String b = addAccount("-B", 100);
        String c = addAccount("-C", 100);
        UUID committed = UUID.randomUUID();
        UUID rejected = UUID.randomUUID();
        UUID staged = UUID.randomUUID();
        var direct = testMysql.directJdbc();

        assertThatThrownBy(() -> readCommittedTransaction().executeWithoutResult(status -> {
            assertThat(jdbcTemplate.queryForObject("SELECT @@session.transaction_isolation", String.class))
                    .isEqualTo("READ-COMMITTED");
            assertThat(accounts.findById(staleDebit ? a : b).orElseThrow().getBalance()).isEqualTo(100L);
            transferService.transfer(command(staged, 5));
            assertThat(entryAmounts(jdbcTemplate, staged)).containsExactly(-5L, 5L);

            independentTransaction().executeWithoutResult(inner ->
                    transferService.transfer(new TransferCommand(a, b, 10, committed, TRAN_DATE)));
            assertThat(direct.queryForList(
                    "SELECT balance FROM accounts WHERE account_no IN (?, ?) ORDER BY account_no", Long.class, a, b))
                    .containsExactly(90L, 110L);

            assertThatThrownBy(() -> transferService.transfer(new TransferCommand(
                    staleDebit ? a : c, staleDebit ? c : b, 20, rejected, TRAN_DATE)))
                    .isInstanceOf(OptimisticLockingFailureException.class)
                    .hasStackTraceContaining("findByAccountNoForUpdate");
            assertThat(status.isRollbackOnly()).isTrue();
        })).isInstanceOf(UnexpectedRollbackException.class);

        assertThat(direct.queryForList("""
                SELECT balance FROM accounts WHERE account_no IN (?, ?, ?) ORDER BY account_no
                """, Long.class, a, b, c)).containsExactly(90L, 110L, 100L);
        assertThat(direct.queryForList("""
                SELECT version FROM accounts WHERE account_no IN (?, ?, ?) ORDER BY account_no
                """, Long.class, a, b, c)).containsExactly(1L, 1L, 0L);
        assertThat(entryAmounts(direct, committed)).containsExactly(-10L, 10L);
        assertThat(entryAmounts(direct, rejected)).isEmpty();
        assertThat(entryAmounts(direct, staged)).isEmpty();
        assertThat(accountVersion(direct, fromAccountNo)).isZero();
        assertThat(accountVersion(direct, toAccountNo)).isZero();
        assertThat(balanceOf(fromAccountNo)).isEqualTo(100_000);
        assertThat(balanceOf(toAccountNo)).isEqualTo(50_000);
    }

    /**
     * 직접 SQL로 상태를 변경할 때도 기대 버전이 일치해야 한다.
     * 상태 변경 전에 읽은 ACTIVE 객체와 오래된 SQL 갱신으로 자금이 이동할 수 없어야 한다.
     */
    @Test
    void rejectsStaleActiveStateAfterVersionedSqlUpdate() {
        var direct = testMysql.directJdbc();
        UUID rejected = UUID.randomUUID();
        assertThatThrownBy(() -> readCommittedTransaction().executeWithoutResult(status -> {
            assertThat(accounts.findById(fromAccountNo).orElseThrow().getStatus()).isEqualTo("ACTIVE");
            long expectedVersion = accountVersion(direct, fromAccountNo);
            assertThat(direct.update("""
                    UPDATE accounts SET status = 'SUSPENDED', version = version + 1
                    WHERE account_no = ? AND version = ?
                    """, fromAccountNo, expectedVersion)).isOne();
            assertThat(direct.update("""
                    UPDATE accounts SET status = 'ACTIVE', version = version + 1
                    WHERE account_no = ? AND version = ?
                    """, fromAccountNo, expectedVersion)).isZero();

            transferService.transfer(command(rejected, 100));
        })).isInstanceOf(OptimisticLockingFailureException.class);
        assertThat(direct.queryForMap("SELECT status, version, balance FROM accounts WHERE account_no = ?", fromAccountNo))
                .containsEntry("status", "SUSPENDED").containsEntry("version", 1L).containsEntry("balance", 100_000L);
        assertThat(accountVersion(direct, toAccountNo)).isZero();
        assertThat(balanceOf(toAccountNo)).isEqualTo(50_000L);
        assertThat(entryAmounts(direct, rejected)).isEmpty();
    }

    /**
     * 잠금 조회 전 이미 변경한 오래된 관리 객체가 자동 flush되는 상황을 구성한다.
     * 자동 flush가 실패하면 독립 TX의 이체와 버전만 남고 상위 TX의 변경은 모두 철회돼야 한다.
     */
    @Test
    void rejectsDirtyStaleAccountWhenLockQueryAutoFlushes() {
        var direct = testMysql.directJdbc();
        String third = addAccount("-C", 100);
        UUID committed = UUID.randomUUID();
        UUID rejected = UUID.randomUUID();

        assertThatThrownBy(() -> readCommittedTransaction().executeWithoutResult(status -> {
            var stale = accounts.findById(fromAccountNo).orElseThrow();
            stale.withdraw(20, LocalDateTime.of(2026, 11, 17, 0, 0));
            independentTransaction().executeWithoutResult(inner ->
                    transferService.transfer(command(committed, 10)));
            transferService.transfer(new TransferCommand(fromAccountNo, third, 30, rejected, TRAN_DATE));
        })).isInstanceOf(OptimisticLockingFailureException.class)
                .hasStackTraceContaining("autoFlushIfRequired");

        assertThat(balanceOf(fromAccountNo)).isEqualTo(99_990);
        assertThat(balanceOf(toAccountNo)).isEqualTo(50_010);
        assertThat(balanceOf(third)).isEqualTo(100);
        assertThat(accountVersion(direct, fromAccountNo)).isOne();
        assertThat(accountVersion(direct, toAccountNo)).isOne();
        assertThat(accountVersion(direct, third)).isZero();
        assertThat(entryAmounts(direct, committed)).containsExactly(-10L, 10L);
        assertThat(entryAmounts(direct, rejected)).isEmpty();
    }

    /**
     * 같은 상위 TX에서 연속 이체하면 이전 flush의 버전과 잔액을 사용해야 한다.
     * 독립 연결은 상위 커밋 전까지 기존 값만 보고, 커밋 후 두 원장 쌍을 함께 읽는다.
     */
    @Test
    void preservesBothTransfersAcrossFlushesInOneTransaction() {
        var direct = testMysql.directJdbc();
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();

        readCommittedTransaction().executeWithoutResult(status -> {
            transferService.transfer(command(first, 10));
            assertThat(accountVersion(jdbcTemplate, fromAccountNo)).isOne();
            transferService.transfer(command(second, 20));
            assertThat(accountVersion(jdbcTemplate, fromAccountNo)).isEqualTo(2);
            assertThat(direct.queryForObject("SELECT balance FROM accounts WHERE account_no = ?", Long.class,
                    fromAccountNo)).isEqualTo(100_000);
            assertThat(entryAmounts(direct, first)).isEmpty();
        });

        assertThat(balanceOf(fromAccountNo)).isEqualTo(99_970);
        assertThat(balanceOf(toAccountNo)).isEqualTo(50_030);
        assertThat(accountVersion(direct, fromAccountNo)).isEqualTo(2);
        assertThat(accountVersion(direct, toAccountNo)).isEqualTo(2);
        assertThat(entryAmounts(direct, first)).containsExactly(-10L, 10L);
        assertThat(entryAmounts(direct, second)).containsExactly(-20L, 20L);
    }

    /**
     * REQUIRED 이체가 flush된 뒤 상위 TX를 명시적으로 롤백한다.
     * 잔액, 원장, 버전 모두 같은 물리 TX에서 원복되어야 한다.
     */
    @Test
    void rollsBackBalancesEntriesAndVersionsWithCaller() {
        var direct = testMysql.directJdbc();
        UUID uuid = UUID.randomUUID();
        readCommittedTransaction().executeWithoutResult(status -> {
            transferService.transfer(command(uuid, 10));
            assertThat(accountVersion(jdbcTemplate, fromAccountNo)).isOne();
            assertThat(accountVersion(jdbcTemplate, toAccountNo)).isOne();
            assertThat(entryAmounts(jdbcTemplate, uuid)).containsExactly(-10L, 10L);
            status.setRollbackOnly();
        });

        assertThat(accountVersion(direct, fromAccountNo)).isZero();
        assertThat(accountVersion(direct, toAccountNo)).isZero();
        assertThat(balanceOf(fromAccountNo)).isEqualTo(100_000);
        assertThat(balanceOf(toAccountNo)).isEqualTo(50_000);
        assertThat(entryAmounts(direct, uuid)).isEmpty();
    }

    private String addAccount(String suffix, long balance) {
        String accountNo = fromAccountNo + suffix;
        insertAccount(accountNo, balance);
        return accountNo;
    }

    private TransactionTemplate readCommittedTransaction() {
        var transaction = new TransactionTemplate(transactionManager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return transaction;
    }

    private TransactionTemplate independentTransaction() {
        var transaction = readCommittedTransaction();
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return transaction;
    }

    private long accountVersion(JdbcTemplate connection, String accountNo) {
        return connection.queryForObject("SELECT version FROM accounts WHERE account_no = ?", Long.class, accountNo);
    }

    private List<Long> entryAmounts(JdbcTemplate connection, UUID uuid) {
        return connection.queryForList("""
                SELECT tran_amount FROM account_entries WHERE tran_uuid = UUID_TO_BIN(?) ORDER BY tran_amount
                """, Long.class, uuid.toString());
    }

    /**
     * 서로 다른 계좌쌍이 같은 UUID로 실제 복합 UNIQUE에서 대기하도록 만든다.
     * 선행 TX를 커밋하면 후행 TX 전체가 롤백되고, 롤백하면 후행 TX가 같은 UUID를 사용할 수 있어야 한다.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void disjointPairsContendForSameUuidUntilFirstTransactionEnds(boolean firstCommits) throws Exception {
        String otherDebit = addAccount("-C", 100_000);
        String otherCredit = addAccount("-D", 50_000);
        UUID uuid = UUID.randomUUID();
        var firstFlushed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var direct = testMysql.directJdbc();

        doAnswer(invocation -> {
            // 후행 이체의 잔액 SQL이 UNIQUE 검사 전에 반영됐음을 같은 연결에서 확인한다.
            entityManager.flush();
            assertAccountPair(jdbcTemplate, otherDebit, otherCredit, 20);
            return jdbcTemplate.queryForObject("""
                    SELECT COALESCE(MAX(tran_seq), 0) FROM account_entries
                    WHERE account_no = ? AND tran_date = ?
                    """, Integer.class, otherDebit, TRAN_DATE);
        }).when(entries).findMaxTranSeq(otherDebit, TRAN_DATE);

        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = workers.submit(() -> readCommittedTransaction().executeWithoutResult(transaction -> {
                transferService.transfer(command(uuid, 10));
                firstFlushed.countDown();
                awaitRelease(release);
                if (!firstCommits) {
                    transaction.setRollbackOnly();
                }
            }));
            try {
                awaitRelease(firstFlushed);
                assertThat(entryAmounts(direct, uuid)).isEmpty();
                var second = workers.submit(() -> catchThrowable(() -> transferService.transfer(
                        new TransferCommand(otherDebit, otherCredit, 20, uuid, TRAN_DATE))));
                testMysql.awaitLockWait("account_entries", "uk_account_entries_uuid_type");
                assertThat(second).isNotDone();
                release.countDown();
                first.get(10, TimeUnit.SECONDS);
                var failure = second.get(10, TimeUnit.SECONDS);
                if (firstCommits) {
                    assertThat(failure).isInstanceOfSatisfying(TransferConflictException.class,
                            conflict -> assertThat(conflict.getReason()).isEqualTo(DUPLICATE_UUID));
                    assertThat(failure).rootCause().isInstanceOfSatisfying(SQLException.class,
                            sql -> assertThat(sql.getErrorCode()).isEqualTo(1062));
                } else {
                    assertThat(failure).isNull();
                }
            } finally {
                release.countDown();
            }
        }

        assertAccountPair(direct, fromAccountNo, toAccountNo, firstCommits ? 10 : 0);
        assertAccountPair(direct, otherDebit, otherCredit, firstCommits ? 0 : 20);
        assertThat(entryAmounts(direct, uuid)).containsExactly(firstCommits ? -10L : -20L, firstCommits ? 10L : 20L);
        assertThat(direct.queryForList("""
                SELECT account_no FROM account_entries WHERE tran_uuid = UUID_TO_BIN(?) ORDER BY tran_type DESC
                """, String.class, uuid.toString())).containsExactly(
                firstCommits ? fromAccountNo : otherDebit, firstCommits ? toAccountNo : otherCredit);
    }

    /**
     * 동일 계좌쌍에 같은 UUID를 다른 금액으로 동시에 보내도 앞선 한 건만 반영돼야 한다.
     * 후행 호출은 실제 계좌 잠금에서 대기한 뒤 사전 조회에서 이미 확정된 UUID를 거절한다.
     */
    @Test
    void samePairRejectsConcurrentReplayWithDifferentAmount() throws Exception {
        UUID uuid = UUID.randomUUID();
        var flushed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var direct = testMysql.directJdbc();

        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = workers.submit(() -> readCommittedTransaction().executeWithoutResult(transaction -> {
                transferService.transfer(command(uuid, 10));
                flushed.countDown();
                awaitRelease(release);
            }));
            try {
                awaitRelease(flushed);
                var second = workers.submit(() -> catchThrowable(() -> transferService.transfer(command(uuid, 20))));
                testMysql.awaitLockWait("accounts", "PRIMARY");
                release.countDown();
                first.get(10, TimeUnit.SECONDS);
                assertThat(second.get(10, TimeUnit.SECONDS)).isInstanceOfSatisfying(TransferConflictException.class,
                        conflict -> {
                            assertThat(conflict.getReason()).isEqualTo(DUPLICATE_UUID);
                            assertThat(conflict.getCause()).isNull();
                        });
            } finally {
                release.countDown();
            }
        }

        assertAccountPair(direct, fromAccountNo, toAccountNo, 10);
        assertThat(entryAmounts(direct, uuid)).containsExactly(-10L, 10L);
    }

    /**
     * 서로 다른 계좌쌍과 UUID는 첫 거래가 열린 상태에서도 별도로 커밋할 수 있어야 한다.
     * 복합 UNIQUE 도입으로 서로 무관한 이체가 전역 직렬화되는 경우를 검출한다.
     */
    @Test
    void disjointPairsWithDifferentUuidsCommitIndependently() throws Exception {
        String otherDebit = addAccount("-C", 100_000);
        String otherCredit = addAccount("-D", 50_000);
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        var direct = testMysql.directJdbc();

        try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            readCommittedTransaction().executeWithoutResult(transaction -> {
                transferService.transfer(command(first, 10));
                var independent = worker.submit(() -> transferService.transfer(
                        new TransferCommand(otherDebit, otherCredit, 20, second, TRAN_DATE)));
                assertThatCode(() -> independent.get(5, TimeUnit.SECONDS)).doesNotThrowAnyException();
                assertThat(entryAmounts(direct, first)).isEmpty();
                assertThat(entryAmounts(direct, second)).containsExactly(-20L, 20L);
            });
        }

        assertAccountPair(direct, fromAccountNo, toAccountNo, 10);
        assertAccountPair(direct, otherDebit, otherCredit, 20);
        assertThat(entryAmounts(direct, first)).containsExactly(-10L, 10L);
    }

    /**
     * 잔액 변경 뒤 계좌별 순번만 충돌하게 만들어 UUID 중복 분류와 구분한다.
     * 사전에 만든 충돌 행을 포함한 해당 TX의 원장·잔액·버전은 모두 원복되어야 한다.
     */
    @Test
    void distinguishesAccountSequenceConflictFromDuplicateUuid() {
        UUID probe = UUID.randomUUID();
        UUID transfer = UUID.randomUUID();
        var direct = testMysql.directJdbc();
        doAnswer(invocation -> {
            // 이미 읽은 다음 순번에 별도 UUID의 원장 행을 삽입해 실제 UNIQUE 위반을 유도한다.
            jdbcTemplate.update("""
                    INSERT INTO account_entries (account_no, tran_date, tran_seq, tran_type, tran_amount, customer_no,
                        tran_uuid, created_datetime, updated_datetime)
                    VALUES (?, ?, 1, 'DEBIT', -1, ?, UUID_TO_BIN(?), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                    """, fromAccountNo, TRAN_DATE, customerNo, probe.toString());
            return 0;
        }).when(entries).findMaxTranSeq(fromAccountNo, TRAN_DATE);

        assertThatThrownBy(() -> transferService.transfer(command(transfer, 10)))
                .isInstanceOfSatisfying(TransferConflictException.class,
                        conflict -> assertThat(conflict.getReason()).isEqualTo(DUPLICATE_ACCOUNT_SEQUENCE))
                .rootCause().isInstanceOfSatisfying(SQLException.class,
                        sql -> assertThat(sql.getErrorCode()).isEqualTo(1062));

        assertAccountPair(direct, fromAccountNo, toAccountNo, 0);
        assertThat(entryAmounts(direct, transfer)).isEmpty();
        assertThat(entryAmounts(direct, probe)).isEmpty();
    }

    /**
     * 정상 이체는 같은 UUID에서 서로 반대 부호의 정확한 두 원장 행을 만든다.
     * 0 이하 금액은 업무 입력에서 차단되어야 하며 기존 커밋 결과에 영향이 없어야 한다.
     */
    @Test
    void signedPairAndAmountValidationRemainInTransferContract() {
        var direct = testMysql.directJdbc();
        UUID uuid = UUID.randomUUID();
        transferService.transfer(command(uuid, 10));

        assertThat(direct.queryForList("""
                SELECT tran_type, tran_amount FROM account_entries
                WHERE tran_uuid = UUID_TO_BIN(?) ORDER BY tran_type DESC
                """, uuid.toString())).containsExactly(Map.of("tran_type", "DEBIT", "tran_amount", -10L),
                Map.of("tran_type", "CREDIT", "tran_amount", 10L));
        assertThatThrownBy(() -> transferService.transfer(command(UUID.randomUUID(), 0)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> transferService.transfer(command(UUID.randomUUID(), -10)))
                .isInstanceOf(IllegalArgumentException.class);
        assertAccountPair(direct, fromAccountNo, toAccountNo, 10);
        assertThat(entryCount()).isEqualTo(2);
    }

    private void assertAccountPair(JdbcTemplate direct, String debit, String credit, long amount) {
        assertThat(direct.queryForMap("SELECT balance, version FROM accounts WHERE account_no = ?", debit))
                .containsEntry("balance", 100_000L - amount).containsEntry("version", amount == 0 ? 0L : 1L);
        assertThat(direct.queryForMap("SELECT balance, version FROM accounts WHERE account_no = ?", credit))
                .containsEntry("balance", 50_000L + amount).containsEntry("version", amount == 0 ? 0L : 1L);
    }

    private static void awaitRelease(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    /**
     * <p><strong>목적</strong> 정상 이체의 잔액과 같은 UUID의 원장 행 두 건을 서비스 호출 종료 후 조회한다.</p>
     * <p><strong>검증 배경</strong> 거래 요청의 금액 변화와 대사에 쓰이는 원장 식별자를 함께 확인해야 한다.</p>
     * <p><strong>사전 조건</strong> 잔액 100,000원과 50,000원의 두 계좌 사이에 새 UUID로 10,000원을 보낸다.</p>
     * <p><strong>기대 결과</strong> JDBC 재조회에서 잔액은 90,000원과 60,000원이고 원장 두 건 모두 요청 UUID를 갖는다.</p>
     * <p><strong>정합성 위험</strong> 한쪽 잔액만 반영되거나 UUID가 다르면 원장과 자금 이동이 일치하지 않을 수 있다.</p>
     */
    @Test
    void transferSuccessfully() {

        // Given. 새 UUID로 두 계좌의 잔액 변동과 원장 두 건을 연결한다.
        UUID uuid = UUID.randomUUID();

        // When. 상위 테스트 트랜잭션 없이 이체 서비스를 호출해 서비스 경계를 종료한다.
        transferService.transfer(command(uuid, 10_000L));

        // Then. 서비스 반환 뒤 JDBC에서 커밋된 양쪽 잔액과 UUID별 원장 건수를 읽는다.
        assertThat(balanceOf(fromAccountNo))
                .isEqualTo(90_000L);

        assertThat(balanceOf(toAccountNo))
                .isEqualTo(60_000L);

        assertThat(entryCount()).isEqualTo(2L);

        long uuidEntries = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM account_entries
                WHERE account_no IN (?, ?)
                  AND BIN_TO_UUID(tran_uuid) = ?
                """,
                Long.class,
                fromAccountNo,
                toAccountNo,
                uuid.toString()
        );

        assertThat(uuidEntries).isEqualTo(2L);
    }

    /**
     * <p><strong>목적</strong> 잔액을 초과하는 이체가 계좌와 원장에 반영되지 않는지 검증한다.</p>
     * <p><strong>검증 배경</strong> 지급 가능 잔액을 넘는 출금은 자금 부족을 원장에 반영하기 전에 차단해야 한다.</p>
     * <p><strong>사전 조건</strong> 출금 잔액 100,000원에서 150,000원을 보내도록 요청한다.</p>
     * <p><strong>기대 결과</strong> IllegalStateException이 발생하고 잔액은 100,000원과 50,000원, 원장은 0건이다.</p>
     * <p><strong>정합성 위험</strong> 거부된 거래의 일부만 남거나 출금 한도가 무너질 수 있다.</p>
     */
    @Test
    void rejectInsufficientBalance() {

        assertThatThrownBy(() ->
                transferService.transfer(
                        command(UUID.randomUUID(), 150_000L)
                )
        ).isInstanceOf(IllegalStateException.class);

        assertThat(balanceOf(fromAccountNo))
                .isEqualTo(100_000L);

        assertThat(balanceOf(toAccountNo))
                .isEqualTo(50_000L);

        assertThat(entryCount()).isZero();
    }

    /**
     * <p><strong>목적</strong> 수취계좌 비활성 오류가 두 계좌와 원장의 부분 반영을 막는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 출금 처리 뒤 수취 검증에서 실패해도 고객 잔액이 감소한 채로 남으면 안 된다.</p>
     * <p><strong>사전 조건</strong> 입금계좌를 SUSPENDED로 바꾸고 10,000원 이체를 호출한다.</p>
     * <p><strong>기대 결과</strong> IllegalStateException 뒤 잔액 두 건이 초기값이고 원장 행은 없다.</p>
     * <p><strong>정합성 위험</strong> 출금만 기록되면 실제 수취인에게 도달하지 않은 금액만큼 잔액이 줄 수 있다.</p>
     */
    @Test
    void rollbackWhenReceivingAccountInactive() {

        jdbcTemplate.update("""
            UPDATE accounts
            SET status = 'SUSPENDED', version = version + 1
            WHERE account_no = ?
            """, toAccountNo);

        assertThatThrownBy(() ->
                transferService.transfer(
                        command(UUID.randomUUID(), 10_000L)
                )
        ).isInstanceOf(IllegalStateException.class);

        assertThat(balanceOf(fromAccountNo))
                .isEqualTo(100_000L);

        assertThat(balanceOf(toAccountNo))
                .isEqualTo(50_000L);

        assertThat(entryCount()).isZero();
    }

    /**
     * <p><strong>목적</strong> 같은 UUID의 두 번째 이체 호출이 거절되는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 응답을 받지 못한 호출이 재전달돼도 이미 기록된 거래를 다시 반영하면 안 된다.</p>
     * <p><strong>사전 조건</strong> 첫 10,000원 이체가 끝난 뒤 동일 UUID와 금액으로 다시 호출한다.</p>
     * <p><strong>기대 결과</strong> 두 번째 호출에서 IllegalStateException이 발생하고 첫 거래의 잔액과 원장 2건만 남는다.</p>
     * <p><strong>정합성 위험</strong> 동일 거래가 이중 출금·입금될 수 있다. 이 사례는 순차 재호출을 검증한다.</p>
     */
    @Test
    void rejectDuplicateTransactionUuid() {

        UUID uuid = UUID.randomUUID();

        transferService.transfer(command(uuid, 10_000L));

        assertThatThrownBy(() ->
                transferService.transfer(command(uuid, 10_000L))
        ).isInstanceOf(IllegalStateException.class);

        assertThat(balanceOf(fromAccountNo))
                .isEqualTo(90_000L);

        assertThat(balanceOf(toAccountNo))
                .isEqualTo(60_000L);

        assertThat(entryCount()).isEqualTo(2L);
    }

    /**
     * <p><strong>목적</strong> 같은 계좌·업무일에 연속 이체할 때 계좌별 순번이 증가하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 같은 날짜의 거래를 순서대로 구별해야 잔액 변경을 대사할 수 있다.</p>
     * <p><strong>사전 조건</strong> 같은 두 계좌에서 동일 업무일에 서로 다른 UUID로 10,000원을 두 차례 이체한다.</p>
     * <p><strong>기대 결과</strong> 양쪽 계좌의 순번은 각각 1, 2이고 잔액은 80,000원과 70,000원이다.</p>
     * <p><strong>정합성 위험</strong> 중복 또는 누락된 순번으로 원장 시계열이 깨질 수 있다.</p>
     */
    @Test
    void incrementTranSeqPerAccountAndDate() {

        transferService.transfer(
                command(UUID.randomUUID(), 10_000L)
        );

        transferService.transfer(
                command(UUID.randomUUID(), 10_000L)
        );

        List<Integer> fromSequences =
                findSequences(fromAccountNo);

        List<Integer> toSequences =
                findSequences(toAccountNo);

        assertThat(fromSequences)
                .containsExactly(1, 2);

        assertThat(toSequences)
                .containsExactly(1, 2);

        assertThat(balanceOf(fromAccountNo))
                .isEqualTo(80_000L);

        assertThat(balanceOf(toAccountNo))
                .isEqualTo(70_000L);
    }

    private List<Integer> findSequences(String accountNo) {

        return jdbcTemplate.queryForList(
                """
                SELECT tran_seq
                FROM account_entries
                WHERE account_no = ?
                  AND tran_date = ?
                ORDER BY tran_seq
                """,
                Integer.class,
                accountNo,
                Date.valueOf(TRAN_DATE)
        );
    }

    /**
     * <p><strong>목적</strong> SQL flush 후에도 외부 트랜잭션이 기존 이체 전체를 롤백할 수 있는지 확인한다.</p>
     * <p><strong>검증 배경</strong> REQUIRED 이체가 외부 트랜잭션의 물리 경계에 참여해야 이후 단계 오류로 잔액과 원장을 함께 원복할 수
     * 있다.</p>
     * <p><strong>사전 조건</strong> READ_COMMITTED TransactionTemplate에서 이체 호출 직후 같은 트랜잭션의 잔액 변경과 원장 두
     * 건을 읽고 예외를 던진다.</p>
     * <p><strong>기대 결과</strong> 경계 종료 후 원래 잔액 두 건과 원장 0건을 확인한다.</p>
     * <p><strong>정합성 위험</strong> flush를 COMMIT으로 오인하거나 이체가 독립 커밋하면 외부 실패에도 돈이 움직인 상태가 남을 수 있다.</p>
     */
    @Test
    void rollbackAfterSqlFlush() {

        // Given. 외부 READ_COMMITTED 트랜잭션을 준비한다.
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);

        transaction.setIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );

        assertThatThrownBy(() ->
                transaction.executeWithoutResult(status -> {

                    // When. REQUIRED 이체가 외부 경계에 참여한 상태에서 원장 SQL을 flush한다.
                    transferService.transfer(
                            command(UUID.randomUUID(), 10_000L)
                    );

                    // 아직 COMMIT 전이지만 SQL Flush 완료
                    assertThat(balanceOf(fromAccountNo))
                            .isEqualTo(90_000L);

                    assertThat(entryCount())
                            .isEqualTo(2L);

                    // 테스트 목적으로 의도적 오류 발생
                    throw new IllegalStateException(
                            "FORCED_ROLLBACK"
                    );
                })
        )
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("FORCED_ROLLBACK");

        // Then. 강제 예외로 외부 경계가 끝난 뒤 두 잔액과 원장 건수를 다시 읽는다.
        assertThat(balanceOf(fromAccountNo))
                .isEqualTo(100_000L);

        assertThat(balanceOf(toAccountNo))
                .isEqualTo(50_000L);

        assertThat(entryCount()).isZero();
    }


    /**
     * <p><strong>목적</strong> 출금계좌의 비관적 행 잠금이 같은 계좌의 이체 완료를 지연시키는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 잠금이 유지되는 동안 다른 거래가 잔액을 확정하면 갱신 손실이 발생할 수 있다.</p>
     * <p><strong>사전 조건</strong> 한 트랜잭션이 SELECT FOR UPDATE를 유지하고 별도 스레드에서 1,000원 이체를 시작한다.</p>
     * <p><strong>기대 결과</strong> 잠금 보유 중 Future 대기 시간 초과와 원장 0건을 관찰한다. 해제 뒤 두 잔액에 1,000원 변동과 원장 2건이
     * 보인다.</p>
     * <p><strong>정합성 위험</strong> 동시 갱신의 순서가 깨질 수 있다. Future의 시간 제한은 MySQL 오류 1205 관측과 구분한다.</p>
     */
    @Test
    void waitForAccountLock() throws Exception {

        // Given. 잠금 보유와 이체를 각각 별도 스레드의 트랜잭션으로 실행한다.
        ExecutorService executor = Executors.newFixedThreadPool(2);

        CountDownLatch lockAcquired = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        CountDownLatch transferStarted = new CountDownLatch(1);

        Future<?> lockHolder = executor.submit(() -> {

            TransactionTemplate transaction = new TransactionTemplate(transactionManager);
            transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
            transaction.executeWithoutResult(status -> {

                // Thread A: 출금계좌에 배타적 잠금 획득
                jdbcTemplate.queryForObject(
                        """
                        SELECT account_no
                        FROM accounts
                        WHERE account_no = ?
                        FOR UPDATE
                        """,
                        String.class,
                        fromAccountNo
                );

                lockAcquired.countDown();

                // 메인 테스트에서 해제할 때까지 잠금 유지
                awaitLatch(releaseLock);
            });
        });

        try {
            // Thread A가 잠금을 획득할 때까지 대기
            assertThat(
                    lockAcquired.await(5, TimeUnit.SECONDS)
            ).isTrue();

            // When. 출금 행의 FOR UPDATE가 확보된 뒤 같은 계좌를 출금하는 이체를 시작한다.
            Future<?> transferFuture = executor.submit(() -> {

                transferStarted.countDown();

                transferService.transfer(
                        command(UUID.randomUUID(), 1_000L)
                );
            });

            assertThat(
                    transferStarted.await(5, TimeUnit.SECONDS)
            ).isTrue();

            // Then. Future 대기 제한과 미반영 상태를 관찰한 뒤 잠금 해제 후의 잔액·원장을 비교한다.
            assertThatThrownBy(() ->
                    transferFuture.get(500, TimeUnit.MILLISECONDS)
            ).isInstanceOf(TimeoutException.class);

            // 아직 COMMIT된 거래 없음
            assertThat(balanceOf(fromAccountNo))
                    .isEqualTo(100_000L);

            assertThat(entryCount()).isZero();

            // Thread A의 트랜잭션 종료 → 잠금 해제
            releaseLock.countDown();

            lockHolder.get(10, TimeUnit.SECONDS);
            transferFuture.get(10, TimeUnit.SECONDS);

            // Thread B 이체 완료
            assertThat(balanceOf(fromAccountNo))
                    .isEqualTo(99_000L);

            assertThat(balanceOf(toAccountNo))
                    .isEqualTo(51_000L);

            assertThat(entryCount()).isEqualTo(2L);

        } finally {
            releaseLock.countDown();
            executor.shutdownNow();
        }
    }

    // CountDownLatch 대기 공통 메서드
    private static void awaitLatch(CountDownLatch latch) {

        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException(
                        "동시성 테스트 대기시간 초과"
                );
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();

            throw new IllegalStateException(
                    "동시성 테스트 중단",
                    e
            );
        }
    }


    /**
     * <p><strong>목적</strong> 같은 두 계좌로 몰리는 동시 이체에서 잔액과 계좌별 순번의 정합성을 확인한다.</p>
     * <p><strong>검증 배경</strong> 공통 계좌 행에 여러 요청이 접근해도 잔액과 동일 일자의 순번이 서로 덮어쓰이지 않아야 한다.</p>
     * <p><strong>사전 조건</strong> 서로 다른 UUID의 1,000원 요청 여섯 개를 같은 출발 신호로 호출한다.</p>
     * <p><strong>기대 결과</strong> 모든 Future가 완료된 후 잔액은 94,000원과 56,000원, 원장은 12건, 각 계좌 순번은 1부터
     * 6까지다.</p>
     * <p><strong>정합성 위험</strong> 잠금이 제 역할을 하지 않으면 이체가 유실되거나 원장 기록이 중복될 수 있다.</p>
     */
    @Test
    void concurrentTransfersKeepBalanceAndSequence()  throws Exception {
        // Given. 같은 계좌 쌍과 업무일을 공유하는 1,000원 이체 여섯 건을 준비한다.
        final int transferCount = 6;
        final long amount = 1_000L;

        ExecutorService executor = Executors.newFixedThreadPool(transferCount);

        CountDownLatch ready = new CountDownLatch(transferCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < transferCount; i++) {

                UUID uuid = UUID.randomUUID();

                Future<?> future = executor.submit(() -> {

                    ready.countDown();

                    // 모든 스레드의 동시 시작을 유도
                    awaitLatch(start);

                    transferService.transfer(
                            command(uuid, amount)
                    );
                });

                futures.add(future);
            }

            assertThat(
                    ready.await(5, TimeUnit.SECONDS)
            ).isTrue();

            // When. 모든 작업이 준비된 뒤 출발 신호를 보내 독립 트랜잭션을 경합시킨다.
            start.countDown();

            // 모든 거래 완료 및 예외 확인
            for (Future<?> future : futures) {
                future.get(20, TimeUnit.SECONDS);
            }

            // Then. 모든 서비스가 반환한 뒤 잔액 합산, 원장 건수, 계좌별 순번을 확인한다.
            // 1. 잔액 정합성
            assertThat(balanceOf(fromAccountNo))
                    .isEqualTo(94_000L);

            assertThat(balanceOf(toAccountNo))
                    .isEqualTo(56_000L);

            // 2. 거래내역 정합성
            assertThat(entryCount()).isEqualTo(12L);

            // 3. 출금계좌 거래순번
            assertThat(findSequences(fromAccountNo))
                    .containsExactly(1, 2, 3, 4, 5, 6);

            // 4. 입금계좌 거래순번
            assertThat(findSequences(toAccountNo))
                    .containsExactly(1, 2, 3, 4, 5, 6);

        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }


    /**
     * <p><strong>목적</strong> 실제 MySQL의 역순 잠금 교착 상태를 오류 코드 1213으로 식별한다.</p>
     * <p><strong>검증 배경</strong> 교착 상태와 일반 대기를 구분하는 근거가 있어야 거래 장애 결과를 올바르게 해석할 수 있다.</p>
     * <p><strong>사전 조건</strong> 두 READ_COMMITTED 트랜잭션이 서로 다른 첫 계좌를 잠근 상태에서 상대 계좌를 요청한다.</p>
     * <p><strong>기대 결과</strong> 한 트랜잭션만 오류를 반환하고 그 원인에 1213이 있으며 양쪽 잔액은 그대로다.</p>
     * <p><strong>정합성 위험</strong> 잠금 예외가 오분류될 수 있다. 이 테스트는 SQL 잠금 시나리오이며 지급 TX2·TX3의 전이를 실행하지
     * 않는다.</p>
     */
    @Test
    void detectDeadlockWithOppositeLockOrder() throws Exception {

        // Given. 두 독립 트랜잭션의 첫 잠금 확보를 맞출 래치를 준비한다.
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch firstLocksAcquired = new CountDownLatch(2);

        try {
            // When. 두 작업에 계좌 순서를 반대로 전달해 상대 잠금을 기다리도록 한다.
            Future<Throwable> txA = executor.submit(() ->
                    tryLockTwoAccounts(
                            fromAccountNo,
                            toAccountNo,
                            firstLocksAcquired
                    )
            );

            Future<Throwable> txB = executor.submit(() ->
                    tryLockTwoAccounts(
                            toAccountNo,
                            fromAccountNo,
                            firstLocksAcquired
                    )
            );

            Throwable errorA = txA.get(15, TimeUnit.SECONDS);
            Throwable errorB = txB.get(15, TimeUnit.SECONDS);

            // Then. 한 작업의 1213 오류를 식별하고 쓰기 없는 잠금 시나리오에서 잔액을 확인한다.
            int failures =
                    (errorA == null ? 0 : 1)
                            + (errorB == null ? 0 : 1);

            // 하나의 트랜잭션만 데드락으로 실패
            assertThat(failures).isEqualTo(1);

            Throwable error = errorA != null ? errorA : errorB;

            assertThat(hasMySqlErrorCode(error, 1213))
                    .isTrue();

            // 잠금 테스트만 수행했으므로 잔액 변경은 없어야 함
            assertThat(balanceOf(fromAccountNo))
                    .isEqualTo(100_000L);

            assertThat(balanceOf(toAccountNo))
                    .isEqualTo(50_000L);

        } finally {
            executor.shutdownNow();
        }
    }

    private Throwable tryLockTwoAccounts(
            String firstAccountNo,
            String secondAccountNo,
            CountDownLatch firstLocksAcquired
    ) {
        try {
            TransactionTemplate transaction = new TransactionTemplate(transactionManager);

            transaction.setIsolationLevel(
                    TransactionDefinition.ISOLATION_READ_COMMITTED
            );

            transaction.executeWithoutResult(status -> {

                // 첫 번째 계좌 잠금
                lockAccountRow(firstAccountNo);

                firstLocksAcquired.countDown();

                // 양쪽 트랜잭션이 첫 잠금을 보유할 때까지 대기
                awaitLatch(firstLocksAcquired);

                // 서로가 보유한 계좌 잠금 요청 → 데드락
                lockAccountRow(secondAccountNo);
            });

            return null;

        } catch (RuntimeException e) {
            return e;
        }
    }

    private void lockAccountRow(String accountNo) {

        jdbcTemplate.queryForObject(
                """
                SELECT account_no
                FROM accounts
                WHERE account_no = ?
                FOR UPDATE
                """,
                String.class,
                accountNo
        );
    }

    private static boolean hasMySqlErrorCode(
            Throwable error,
            int expectedCode
    ) {
        for (Throwable cause = error;
             cause != null;
             cause = cause.getCause()) {

            if (cause instanceof SQLException sql) {
                for (SQLException current = sql;
                     current != null;
                     current = current.getNextException()) {

                    if (current.getErrorCode() == expectedCode) {
                        return true;
                    }
                }
            }
        }
        return false;
    }


}
