package com.portfolio.payout.testsupport;

import com.portfolio.payout.deposit.service.DepositTransferService;
import com.portfolio.payout.deposit.service.TransferCommand;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 검수 전용 DB에서 N01 fixture 정리의 소유권, 원자성 및 실제 잠금 순서를 검증한다. */
@IsolatedMysqlTest
@SpringBootTest
class FixtureCleanupIntegrationTest {

    private static final LocalDate DATE = LocalDate.of(2026, 11, 28);

    private final List<TestFixture> createdFixtures = new ArrayList<>();
    private final HashSet<String> createdTransactions = new HashSet<>();

    @Autowired TestMysql mysql;
    @Autowired DepositTransferService transfers;
    @Autowired PlatformTransactionManager manager;

    /**
     * 서로 다른 fixture의 정상 이체는 양쪽 정리를 모두 거부한다.
     * 지급 상품·마스터·이력과 무관 대조군을 포함한 전체 행이 두 거부 전후 동일해야 한다.
     */
    @Test
    void rejectsCrossFixtureCleanupAndPreservesAllEvidence() {
        var jdbc = mysql.directJdbc();
        var owner = fixture(jdbc, 2, true);
        var peer = fixture(jdbc, 1, false);
        var control = fixture(jdbc, 1, false);
        UUID uuid = transfer(owner.first(), peer.first(), 10);
        var before = snapshot(jdbc, owner, peer, control, uuid);
        assertThat(balances(jdbc, owner.first(), peer.first())).containsExactly(90L, 110L);
        assertThat(ledger(jdbc, uuid)).hasSize(2);

        for (var fixture : List.of(owner, peer)) {
            assertThatThrownBy(fixture.cleanup()::clean)
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .hasMessageContaining("외부 계좌 또는 고객");
            assertThat(snapshot(jdbc, owner, peer, control, uuid)).isEqualTo(before);
        }
        System.out.println("N01_T01_T02 before=" + before + " after=" + snapshot(jdbc, owner, peer, control, uuid));
    }

    /** 양쪽 계좌가 한 fixture에 속한 정상 이체와 지급 데이터는 함께 삭제한다. */
    @Test
    void cleansCompleteOwnedPairAndPreservesUnrelatedFixture() {
        var jdbc = mysql.directJdbc();
        var owner = fixture(jdbc, 2, true);
        var peer = fixture(jdbc, 1, false);
        UUID uuid = transfer(owner.first(), owner.keys().getLast(), 10);
        var control = customerAccounts(jdbc, peer);
        try {
            owner.cleanup().clean();
            assertThat(ledger(jdbc, uuid)).isEmpty();
            assertThat(customerAccounts(jdbc, owner)).allSatisfy(rows -> assertThat((List<?>) rows).isEmpty());
            assertThat(jdbc.queryForList("SELECT * FROM event_products WHERE event_product_id=?", owner.eventId())).isEmpty();
            assertThat(jdbc.queryForList("SELECT * FROM events_payouts WHERE event_id=?", owner.eventId())).isEmpty();
            assertThat(jdbc.queryForList("SELECT * FROM events_payouts_history WHERE event_product_id=?", owner.eventId())).isEmpty();
            assertThat(customerAccounts(jdbc, peer)).isEqualTo(control);
        } finally {
            peer.cleanup().clean();
        }
    }

    /** 소유권 등록이 없는 불완전 원장은 확인 불가로 실패하며 원장과 계좌를 보존한다. */
    @Test
    void rejectsUnregisteredIncompleteLedger() {
        var jdbc = mysql.directJdbc();
        var owner = fixture(jdbc, 1, false);
        String account = owner.first();
        UUID uuid = newTransaction();
        jdbc.update("""
                INSERT INTO account_entries (account_no,tran_date,tran_seq,tran_type,tran_amount,customer_no,
                    tran_uuid,created_datetime,updated_datetime)
                VALUES (?, ?, 1,'DEBIT',-10,?,UUID_TO_BIN(?),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """, account, DATE, account, uuid.toString());
        var before = List.of(customerAccounts(jdbc, owner), ledger(jdbc, uuid));
        assertThatThrownBy(owner.cleanup()::clean).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("입출금 원장 쌍을 확인할 수 없는");
        assertThat(List.of(customerAccounts(jdbc, owner), ledger(jdbc, uuid))).isEqualTo(before);
    }

    /** 원장 양쪽이 소유 계좌더라도 외부 지급 데이터가 같은 UUID를 참조하면 정리하지 않는다. */
    @Test
    void rejectsOwnedLedgerReferencedByExternalPayout() {
        var jdbc = mysql.directJdbc();
        var owner = fixture(jdbc, 2, true);
        var peer = fixture(jdbc, 2, true);
        var control = fixture(jdbc, 1, false);
        UUID uuid = transfer(owner.first(), owner.keys().getLast(), 10);
        jdbc.update("UPDATE events_payouts SET tran_uuid=UUID_TO_BIN(?) WHERE payout_id=?",
                uuid.toString(), peer.eventId());
        var before = List.of(snapshot(jdbc, owner, peer, control, uuid), snapshot(jdbc, peer, owner, control, uuid));
        assertThatThrownBy(owner.cleanup()::clean).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("외부 지급 마스터 또는 지급 이력");
        assertThat(List.of(snapshot(jdbc, owner, peer, control, uuid), snapshot(jdbc, peer, owner, control, uuid)))
                .isEqualTo(before);
        control.cleanup().clean();
    }

    /** 외부 이체가 계좌 잠금을 먼저 잡으면 cleanup은 커밋 이후 최신 두 원장을 보아야 한다. */
    @Test
    void transferFirstMakesWaitingCleanupRejectCommittedPair() throws Exception {
        var jdbc = mysql.directJdbc();
        var owner = fixture(jdbc, 1, false);
        var peer = fixture(jdbc, 1, false);
        var command = command(owner.first(), peer.first(), 10);
        var moved = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var outer = new TransactionTemplate(manager);
            outer.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
            var move = threads.submit(() -> outer.executeWithoutResult(status -> {
                transfers.transfer(command);
                moved.countDown();
                await(finish);
            }));
            try {
                await(moved);
                var cleanup = threads.submit(owner.cleanup()::clean);
                mysql.awaitLockWait("accounts", "PRIMARY");
                assertThat(cleanup).isNotDone();
                finish.countDown();
                move.get(10, TimeUnit.SECONDS);
                assertThatThrownBy(() -> cleanup.get(10, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(DataIntegrityViolationException.class);
            } finally {
                finish.countDown();
            }
        }
        assertThat(balances(jdbc, owner.first(), peer.first())).containsExactly(90L, 110L);
        assertThat(ledger(jdbc, command.tranUuid())).hasSize(2);
        assertThat(jdbc.queryForList("SELECT version FROM accounts WHERE account_no IN (?,?)",
                Long.class, owner.first(), peer.first())).containsExactly(1L, 1L);
    }

    /** cleanup이 먼저 삭제 잠금을 잡으면 대기한 실제 이체는 계좌 삭제 후 전체 실패한다. */
    @Test
    void cleanupFirstMakesWaitingTransferFailWithoutFinancialChange() throws Exception {
        var jdbc = mysql.directJdbc();
        var owner = fixture(jdbc, 1, false);
        var peer = fixture(jdbc, 1, false);
        var before = customerAccounts(jdbc, peer);
        var command = command(owner.first(), peer.first(), 10);
        try (var gate = mysql.source(TestMysql.PORT, false).getConnection();
             var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            gate.setAutoCommit(false);
            try {
                try (var s = gate.prepareStatement("SELECT customer_no FROM customers WHERE customer_no=? FOR UPDATE")) {
                    s.setString(1, owner.first());
                    try (var result = s.executeQuery()) {
                        assertThat(result.next()).isTrue();
                    }
                }
                var cleanup = threads.submit(owner.cleanup()::clean);
                mysql.awaitLockWait("customers", "PRIMARY");
                var move = threads.submit(() -> transfers.transfer(command));
                mysql.awaitLockWait("accounts", "PRIMARY");
                assertThat(move).isNotDone();
                gate.commit();
                cleanup.get(10, TimeUnit.SECONDS);
                assertThatThrownBy(() -> move.get(10, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(IllegalArgumentException.class);
            } finally {
                gate.rollback();
            }
        } finally {
            assertThat(customerAccounts(jdbc, peer)).isEqualTo(before);
            assertThat(ledger(jdbc, command.tranUuid())).isEmpty();
            peer.cleanup().clean();
        }
    }

    private TestFixture fixture(JdbcTemplate jdbc, int count, boolean payout) {
        var cleanup = new CommittedFixtures(jdbc);
        var prefix = "N" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        var keys = java.util.stream.IntStream.range(0, count).mapToObj(i -> prefix + i).toList();
        Long id = payout ? java.util.concurrent.ThreadLocalRandom.current().nextLong(1_000_000, 20_000_000) : null;
        cleanup.create(() -> {
            for (String key : keys) {
                jdbc.update("""
                        INSERT INTO customers VALUES (?, '2026-01-01', 'ACTIVE', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                        """, key);
                jdbc.update("""
                        INSERT INTO accounts (account_no,customer_no,account_open_date,account_type,status,balance,
                            created_datetime,updated_datetime)
                        VALUES (?, ?, '2026-01-01','DEMAND','ACTIVE',100,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                        """, key, key);
                cleanup.accountInserted(key);
            }
            if (payout) seedPayout(jdbc, keys, id);
            return new CommittedFixtures.Owner(keys, id, id);
        });
        var fixture = new TestFixture(cleanup, keys, id);
        createdFixtures.add(fixture);
        return fixture;
    }

    private void seedPayout(JdbcTemplate jdbc, List<String> keys, long id) {
        String uuid = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO event_main VALUES (?, 'TEST','ATTENDANCE',2026,'N01','ACTIVE','2026-01-01',
                    '2027-01-01',?,100,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """, id, keys.getFirst());
        jdbc.update("""
                INSERT INTO event_products VALUES (?,?,'TEST','N01','ACTIVE','DAILY',10,
                    UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """, id, id);
        jdbc.update("""
                INSERT INTO events_payouts VALUES (?,?,?,?,'2026-11-28',?,?,UUID_TO_BIN(?),'2026-11-28',
                    10,'PROCESSING',UTC_TIMESTAMP(6),NULL,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """, id, id, id, keys.getLast(), keys.getFirst(), keys.getLast(), uuid);
        jdbc.update("""
                INSERT INTO events_payouts_history VALUES (?,'2026-11-28',?,1,UUID_TO_BIN(?),1,'PROCESSING',
                   NULL,NULL,?,?,'2026-11-28','SYSTEM','TEST',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """, id, id, uuid, keys.getLast(), id);
    }

    private List<?> snapshot(JdbcTemplate jdbc, TestFixture owner, TestFixture peer, TestFixture control, UUID uuid) {
        return List.of(customerAccounts(jdbc, owner), customerAccounts(jdbc, peer), customerAccounts(jdbc, control),
                jdbc.queryForList("SELECT * FROM event_main WHERE event_id=?", owner.eventId()),
                jdbc.queryForList("SELECT * FROM event_products WHERE event_id=?", owner.eventId()),
                jdbc.queryForList("SELECT payout_id,event_id,event_product_id,customer_no,payout_period_key,debit_account_no,credit_account_no,HEX(tran_uuid) AS uuid,tran_date,payout_amount,payout_status,processing_started_datetime,completed_datetime,created_datetime,updated_datetime FROM events_payouts WHERE event_id=?", owner.eventId()),
                jdbc.queryForList("SELECT payout_history_id,tran_date,payout_id,attempt_no,HEX(tran_uuid) AS uuid,tran_seq,tran_status,error_code,error_message,customer_no,event_product_id,payout_period_key,processed_by_type,processed_by_id,created_datetime,updated_datetime FROM events_payouts_history WHERE event_product_id=?",
                        owner.eventId()), ledger(jdbc, uuid));
    }

    private List<?> customerAccounts(JdbcTemplate jdbc, TestFixture fixture) {
        return fixture.keys().stream().flatMap(key -> java.util.stream.Stream.of(
                jdbc.queryForList("SELECT * FROM customers WHERE customer_no=?", key),
                jdbc.queryForList("SELECT * FROM accounts WHERE account_no=?", key))).toList();
    }

    private List<Long> balances(JdbcTemplate jdbc, String owner, String peer) {
        return List.of(jdbc.queryForObject("SELECT balance FROM accounts WHERE account_no=?", Long.class, owner),
                jdbc.queryForObject("SELECT balance FROM accounts WHERE account_no=?", Long.class, peer));
    }

    private List<?> ledger(JdbcTemplate jdbc, UUID uuid) {
        return jdbc.queryForList("""
                SELECT entry_id, account_no, customer_no, tran_seq, tran_date, tran_type, tran_amount,
                    HEX(tran_uuid) AS uuid, created_datetime, updated_datetime
                FROM account_entries WHERE tran_uuid=UUID_TO_BIN(?) ORDER BY entry_id
                """, uuid.toString());
    }

    private UUID transfer(String from, String to, long amount) {
        var command = command(from, to, amount);
        transfers.transfer(command);
        return command.tranUuid();
    }

    private TransferCommand command(String from, String to, long amount) {
        return new TransferCommand(from, to, amount, newTransaction(), DATE);
    }

    private UUID newTransaction() {
        UUID uuid = UUID.randomUUID();
        createdTransactions.add(uuid.toString());
        return uuid;
    }

    /**
     * 이 테스트가 두 fixture의 INSERT를 모두 확인한 경우에만 합성 증거 전체를 한 TX에서 정리한다.
     * 테스트되지 않은 UUID나 외부 계좌가 발견되면 손대지 않고 청소를 실패시킨다.
     */
    @AfterEach
    void retireTestOwnedEvidence() {
        if (createdFixtures.isEmpty()) return;
        var jdbc = mysql.directJdbc();
        var keys = createdFixtures.stream().flatMap(fixture -> fixture.keys().stream()).sorted().toList();
        var payoutIds = createdFixtures.stream().map(TestFixture::eventId).filter(java.util.Objects::nonNull).toList();
        var tx = new TransactionTemplate(new JdbcTransactionManager(jdbc.getDataSource()));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        tx.executeWithoutResult(status -> {
            for (String key : keys) {
                assertThat(jdbc.queryForList("SELECT customer_no FROM accounts WHERE account_no=? FOR UPDATE",
                        String.class, key)).allMatch(key::equals);
                assertThat(jdbc.queryForList("""
                        SELECT BIN_TO_UUID(tran_uuid) FROM account_entries WHERE account_no=? FOR UPDATE
                        """, String.class, key)).allMatch(createdTransactions::contains);
            }
            for (String uuid : createdTransactions.stream().sorted().toList()) {
                var rows = jdbc.queryForList("""
                        SELECT account_no,customer_no FROM account_entries WHERE tran_uuid=UUID_TO_BIN(?) FOR UPDATE
                        """, uuid);
                assertThat(rows).allMatch(row -> keys.contains(row.get("account_no")) && keys.contains(row.get("customer_no")));
                assertThat(jdbc.queryForList("""
                        SELECT payout_id FROM events_payouts WHERE tran_uuid=UUID_TO_BIN(?) FOR UPDATE
                        """, Long.class, uuid)).allMatch(payoutIds::contains);
                assertThat(jdbc.queryForList("""
                        SELECT payout_id FROM events_payouts_history WHERE tran_uuid=UUID_TO_BIN(?) FOR UPDATE
                        """, Long.class, uuid)).allMatch(payoutIds::contains);
                jdbc.update("DELETE FROM account_entries WHERE tran_uuid=UUID_TO_BIN(?)", uuid);
            }
            for (long id : payoutIds) {
                jdbc.update("DELETE FROM events_payouts_history WHERE payout_id=?", id);
                jdbc.update("DELETE FROM events_payouts WHERE payout_id=? AND event_id=? AND event_product_id=?", id, id, id);
                jdbc.update("DELETE FROM event_products WHERE event_product_id=? AND event_id=?", id, id);
                jdbc.update("DELETE FROM event_main WHERE event_id=?", id);
            }
            for (String key : keys) {
                jdbc.update("DELETE FROM accounts WHERE account_no=? AND customer_no=?", key, key);
                jdbc.update("DELETE FROM customers WHERE customer_no=?", key);
            }
        });
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }

    private record TestFixture(CommittedFixtures cleanup, List<String> keys, Long eventId) {
        String first() { return keys.getFirst(); }
    }
}
