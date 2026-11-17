
package com.portfolio.payout.deposit.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Date;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("local")
class DepositTransferServiceIntegrationTest {

    private static final LocalDate TRAN_DATE =
            LocalDate.of(2026, 11, 17);

    @Autowired
    private DepositTransferService transferService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private String customerNo;
    private String fromAccountNo;
    private String toAccountNo;

    @BeforeEach
    void setUp() {

        String suffix = UUID.randomUUID()
                .toString()
                .replace("-", "")
                .substring(0, 12);

        customerNo = "T5C" + suffix;
        fromAccountNo = "T5A" + suffix;
        toAccountNo = "T5B" + suffix;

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
    }

    @AfterEach
    void tearDown() {

        // FK 참조 관계를 고려하여 자식부터 삭제
        jdbcTemplate.update("""
            DELETE FROM account_entries
            WHERE account_no IN (?, ?)
            """,
                fromAccountNo, toAccountNo
        );

        jdbcTemplate.update("""
            DELETE FROM accounts
            WHERE account_no IN (?, ?)
            """,
                fromAccountNo, toAccountNo
        );

        jdbcTemplate.update("""
            DELETE FROM customers
            WHERE customer_no = ?
            """,
                customerNo
        );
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

    // TEST 1. 정상 이체 및 COMMIT
    @Test
    void transferSuccessfully() {

        UUID uuid = UUID.randomUUID();

        transferService.transfer(command(uuid, 10_000L));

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

    // TEST 2. 잔액 부족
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

    // TEST 3. 입금계좌 비활성
    @Test
    void rollbackWhenReceivingAccountInactive() {

        jdbcTemplate.update("""
            UPDATE accounts
            SET status = 'SUSPENDED'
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

    // TEST 4. 동일 UUID 재요청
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

    // TEST 5. 반복 이체 시 TRAN_SEQ 증가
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

    // TEST 6. SQL Flush 이후 강제 ROLLBACK
    @Test
    void rollbackAfterSqlFlush() {

        TransactionTemplate transaction = new TransactionTemplate(transactionManager);

        transaction.setIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );

        assertThatThrownBy(() ->
                transaction.executeWithoutResult(status -> {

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

        // 외부 트랜잭션 롤백 이후 확인
        assertThat(balanceOf(fromAccountNo))
                .isEqualTo(100_000L);

        assertThat(balanceOf(toAccountNo))
                .isEqualTo(50_000L);

        assertThat(entryCount()).isZero();
    }


    @Test // TEST 7. 계좌 잠금 대기 테스트
    void waitForAccountLock() throws Exception {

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

            // Thread B: 동일 계좌를 사용하는 실제 이체
            Future<?> transferFuture = executor.submit(() -> {

                transferStarted.countDown();

                transferService.transfer(
                        command(UUID.randomUUID(), 1_000L)
                );
            });

            assertThat(
                    transferStarted.await(5, TimeUnit.SECONDS)
            ).isTrue();

            // 계좌 잠금이 유지되는 동안 이체가 완료되면 안 됨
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


    @Test // TEST 8. 동시 이체 및 TRAN_SEQ 정합성 - 6개 스레드가 동일한 계좌에서 동시에 1,000원씩 이체
    void concurrentTransfersKeepBalanceAndSequence()  throws Exception {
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

            start.countDown();

            // 모든 거래 완료 및 예외 확인
            for (Future<?> future : futures) {
                future.get(20, TimeUnit.SECONDS);
            }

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


    @Test // TEST 9. 데드락 발생 테스트
    void detectDeadlockWithOppositeLockOrder() throws Exception {

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch firstLocksAcquired = new CountDownLatch(2);

        try {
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
