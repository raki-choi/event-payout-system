package com.portfolio.payout.testsupport;

import com.portfolio.payout.deposit.service.DepositTransferService;
import com.portfolio.payout.deposit.service.TransferCommand;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 독립 JDBC로 지급 증거 전체의 보존과 정상 정리를 검증한다. 거부된 합성 데이터는 검수 DB에 남긴다. */
@IsolatedMysqlTest
@TestPropertySource(properties = "payout.test.evidence-group=n02")
@SpringBootTest
class FixturePayoutEvidenceIntegrationTest {

    private static final LocalDate DATE = LocalDate.of(2026, 11, 28);
    private static final String STARTED = "2026-11-27 15:00:00.123456";
    private static final String COMPLETED = "2026-11-27 15:00:01.123456";

    @Autowired TestMysql mysql;
    @Autowired DepositTransferService transfers;

    private JdbcTemplate observer;
    private Fixture subject;
    private Fixture control;

    @BeforeEach
    void setUp() {
        observer = mysql.directJdbc();
        subject = fixture(true);
        control = fixture(true);
    }

    /** COMPLETED와 정상 이력만 커밋된 경우에도 원장 0행은 전체 증거 보존으로 이어져야 한다. */
    @Test
    void preservesCompletedPayoutWithoutLedger() {
        finish(subject, "COMPLETED", 1);
        assertThat(snapshot(subject).getLast()).isEmpty();
        assertPreserved("N02-T01", subject.cleanup()::clean);
    }

    /** COMPLETED의 불완전 원장이나 지급 정보 불일치는 건수와 무관하게 전체 삭제를 차단한다. */
    @ParameterizedTest
    @ValueSource(strings = {"single", "account", "amount", "owner", "sign", "date", "extra"})
    void preservesIncompleteOrMismatchedCompletedLedger(String defect) {
        finish(subject, "COMPLETED", 1);
        boolean wrongDate = "date".equals(defect);
        boolean wrongAmount = "amount".equals(defect);
        boolean wrongSign = "sign".equals(defect);
        entry(subject.debit(), subject.debit(), subject.uuid(), wrongDate ? DATE.plusDays(1) : DATE,
                1, "DEBIT", wrongAmount ? -101 : wrongSign ? 100 : -100);
        if (!"single".equals(defect)) {
            String account = "account".equals(defect) ? subject.other() : subject.credit();
            String owner = "owner".equals(defect) ? subject.other() : account;
            entry(account, owner, subject.uuid(), wrongDate ? DATE.plusDays(1) : DATE,
                    1, "CREDIT", wrongAmount ? 101 : wrongSign ? -100 : 100);
        }
        if ("extra".equals(defect)) {
            entry(subject.other(), subject.other(), subject.uuid(), DATE, 1, "FEE", -1);
        }
        assertPreserved("N02-T02 " + defect, subject.cleanup()::clean);
    }

    /** 미지급 상태의 자금 이동과 보류·미지원 상태를 삭제하면 조사에 필요한 정보가 사라진다. */
    @ParameterizedTest
    @ValueSource(strings = {"PROCESSING", "FAILED", "REVIEW_REQUIRED", "processing"})
    void preservesUnpaidOrUnsupportedPayoutWithUnsafeEvidence(String state) {
        if (!"PROCESSING".equals(state)) {
            finish(subject, state, 1);
        }
        if ("PROCESSING".equals(state) || "FAILED".equals(state)) {
            pair(subject, subject.uuid());
        }
        assertPreserved("N02-T03 " + state, subject.cleanup()::clean);
    }

    /** 현재와 과거 이력의 순서·업무키·완료 일시가 어긋나면 정상처럼 보이는 행까지 보존해야 한다. */
    @ParameterizedTest
    @ValueSource(strings = {"missingFirst", "missingLast", "status", "period", "date", "customer", "product",
            "uuid", "attempt", "interleaved", "previousMissing", "completionMissing", "completionMismatch"})
    void preservesPayoutWithMissingOrContradictoryHistory(String defect) {
        UUID original = subject.uuid();
        if (List.of("attempt", "interleaved", "previousMissing").contains(defect)) {
            var previous = subject;
            subject = retry(subject, "attempt".equals(defect) ? 3 : 2);
            if ("interleaved".equals(defect)) {
                append(previous, previous.uuid(), 1, 3, "FAILED", STARTED);
            } else if ("previousMissing".equals(defect)) {
                observer.update("DELETE FROM events_payouts_history WHERE payout_id = ? AND attempt_no = 1",
                        subject.id());
            }
        } else {
            finish(subject, "COMPLETED", 1);
            pair(subject, original);
            switch (defect) {
                case "missingFirst" -> changeHistory("DELETE FROM events_payouts_history", 1);
                case "missingLast" -> changeHistory("DELETE FROM events_payouts_history", 2);
                case "status" -> changeHistory("UPDATE events_payouts_history SET tran_status = 'FAILED'", 2);
                case "period" -> changeHistory("UPDATE events_payouts_history SET payout_period_key = 'ONCE'", 1);
                case "date" -> changeHistory("UPDATE events_payouts_history SET tran_date = '2026-11-29'", 1);
                case "customer" -> changeHistory("UPDATE events_payouts_history SET customer_no = '" + subject.other() + "'", 1);
                case "product" -> changeHistory("UPDATE events_payouts_history SET event_product_id = 42", 1);
                case "uuid" -> changeHistory("UPDATE events_payouts_history SET tran_uuid = UUID_TO_BIN(UUID())", 2);
                case "completionMissing" -> observer.update("""
                        UPDATE events_payouts SET completed_datetime = NULL WHERE payout_id = ?
                        """, subject.id());
                case "completionMismatch" -> observer.update("""
                        UPDATE events_payouts SET completed_datetime = '2026-11-27 15:00:02.123456' WHERE payout_id = ?
                        """, subject.id());
                default -> throw new AssertionError(defect);
            }
        }
        assertPreserved("N02-T04 " + defect, subject.cleanup()::clean);
    }

    /** 정상 완료 원장이 있어도 과거 FAILED 시도의 자금 이동은 전체 정리 거부 대상이다. */
    @Test
    void preservesPaymentEvidenceOnPreviousFailedAttempt() {
        var previous = subject;
        subject = retry(subject, 2);
        finish(subject, "COMPLETED", 2);
        pair(subject, subject.uuid());
        entry(previous.debit(), previous.debit(), previous.uuid(), DATE, 2, "DEBIT", -100);
        entry(previous.credit(), previous.credit(), previous.uuid(), DATE, 2, "CREDIT", 100);
        assertPreserved("N02-T05", subject.cleanup()::clean);
    }

    /** 완결된 정상 미지급·완료·재시도·일반 이체는 대상만 정리하고 무관 대조군을 보존한다. */
    @ParameterizedTest
    @ValueSource(strings = {"processing", "failed", "completed", "retryProcessing", "retryCompleted", "transfer"})
    void cleansOnlyCompleteOwnedEvidence(String kind) {
        UUID transferUuid = null;
        switch (kind) {
            case "processing" -> { }
            case "failed" -> finish(subject, "FAILED", 1);
            case "completed" -> {
                finish(subject, "COMPLETED", 1);
                pair(subject, subject.uuid());
            }
            case "retryProcessing" -> subject = retry(subject, 2);
            case "retryCompleted" -> {
                subject = retry(subject, 2);
                finish(subject, "COMPLETED", 2);
                pair(subject, subject.uuid());
            }
            case "transfer" -> {
                subject.cleanup().clean();
                subject = fixture(false);
                transferUuid = UUID.randomUUID();
                transfers.transfer(new TransferCommand(subject.debit(), subject.credit(), 10, transferUuid, DATE));
                assertThat(snapshot(subject).getLast()).hasSize(2);
            }
            default -> throw new AssertionError(kind);
        }
        var before = snapshot(subject);
        var untouched = snapshot(control);
        subject.cleanup().clean();
        var after = snapshot(subject);
        assertThat(after).allSatisfy(rows -> assertThat(rows).isEmpty());
        assertThat(snapshot(control)).isEqualTo(untouched);
        System.out.println("N02-T06 " + kind + " before=" + before + " after=" + after + " control=" + untouched);
        control.cleanup().clean();
    }

    /** 일반 정리는 등록한 행도 증거로 본다. 명시적 후처리는 등록 행을 제외한 계약이 성립할 때만 성공한다. */
    @Test
    void cleansOnlyExactCommittedSyntheticEntriesThroughExplicitAftercare() {
        insertRegisteredDebit();
        assertPreserved("N02-T07 ordinary", subject.cleanup()::clean);
        var untouched = snapshot(control);
        subject.cleanup().cleanAfterSyntheticEntries();
        assertThat(snapshot(subject)).allSatisfy(rows -> assertThat(rows).isEmpty());
        assertThat(snapshot(control)).isEqualTo(untouched);
    }

    /** 미등록·실패한 INSERT·등록 후 변경·외부 원장 및 외부 지급 역참조를 일괄 삭제하면 안 된다. */
    @ParameterizedTest
    @ValueSource(strings = {"unregistered", "failedInsert", "changed", "missing", "externalAccount", "externalHistory", "externalMaster"})
    void rejectsAftercareOutsideConfirmedScope(String defect) {
        if ("failedInsert".equals(defect)) {
            entry(subject.debit(), subject.debit(), subject.uuid(), DATE, 1, "DEBIT", -100);
            assertThatThrownBy(this::insertRegisteredDebit).isInstanceOf(DataIntegrityViolationException.class);
        } else {
            insertRegisteredDebit();
            switch (defect) {
                case "unregistered" -> entry(subject.credit(), subject.credit(), subject.uuid(), DATE, 1, "CREDIT", 100);
                case "changed" -> observer.update("""
                        UPDATE account_entries SET tran_amount = -99 WHERE tran_uuid = UUID_TO_BIN(?)
                        """, subject.uuid().toString());
                case "missing" -> observer.update("""
                        DELETE FROM account_entries WHERE tran_uuid = UUID_TO_BIN(?)
                        """, subject.uuid().toString());
                case "externalAccount" -> entry(control.credit(), control.credit(), subject.uuid(), DATE, 1, "CREDIT", 100);
                case "externalHistory" -> append(control, subject.uuid(), 1, 9, "FAILED", STARTED);
                case "externalMaster" -> observer.update("""
                        UPDATE events_payouts SET tran_uuid = UUID_TO_BIN(?) WHERE payout_id = ?
                        """, subject.uuid().toString(), control.id());
                default -> throw new AssertionError(defect);
            }
        }
        assertPreserved("N02-T07 " + defect, subject.cleanup()::cleanAfterSyntheticEntries);
    }

    /**
     * 실제 INSERT 커밋 직후 JDBC 응답 오류를 주입한다.
     * 커밋 반환이 불명확한 행을 등록하면 후처리가 조사 증거를 삭제할 수 있다.
     */
    @Test
    void preservesSyntheticEntryWhenCommitAcknowledgementIsUnknown() {
        var loseReply = new AtomicBoolean();
        useFaultingWriter((connection, method, args) -> {
            if ("commit".equals(method) && loseReply.getAndSet(false)) {
                throw new SQLException("injected fixture COMMIT acknowledgement loss", "08007");
            }
        });
        loseReply.set(true);
        assertThatThrownBy(this::insertRegisteredDebit)
                .hasRootCauseMessage("injected fixture COMMIT acknowledgement loss");
        assertThat(snapshot(subject).getLast()).hasSize(1);
        assertPreserved("N02-T07 unknownCommit", subject.cleanup()::cleanAfterSyntheticEntries);
    }

    /**
     * 실제 MySQL 오류를 마지막 고객 DELETE에서 유발한다.
     * 같은 연결에서 앞선 지급 삭제를 관찰한 뒤 독립 JDBC로 전체 삭제가 원복됐는지 확인한다.
     */
    @Test
    void rollsBackEarlierDeletesWhenFinalDeleteFails() {
        useFaultingWriter((connection, method, args) -> {
            if ("prepareStatement".equals(method) && args[0] instanceof String sql
                    && sql.startsWith("DELETE FROM customers")) {
                try (var select = connection.prepareStatement("SELECT COUNT(*) FROM events_payouts WHERE payout_id = ?")) {
                    select.setLong(1, subject.id());
                    try (var rows = select.executeQuery()) {
                        assertThat(rows.next()).isTrue();
                        assertThat(rows.getLong(1)).isZero();
                    }
                    try (var invalid = connection.createStatement()) {
                        invalid.executeQuery("SELECT missing_cleanup_column FROM customers");
                    }
                }
            }
        });
        var before = List.of(snapshot(subject), snapshot(control));
        assertThatThrownBy(subject.cleanup()::clean).rootCause().isInstanceOfSatisfying(SQLException.class,
                failure -> assertThat(failure.getErrorCode()).isEqualTo(1054));
        var after = List.of(snapshot(subject), snapshot(control));
        assertThat(after).isEqualTo(before);
        System.out.println("N02-T06 rollback before=" + before + " after=" + after);
    }

    /** 다른 UUID 이력이 고객·상품 중 어느 쪽을 참조하더라도 두 정리 경로는 증거를 보존한다. */
    @ParameterizedTest
    @CsvSource({"customer,false", "product,false", "both,false", "customer,true", "product,true", "both,true"})
    void preservesExternalHistoryLinkedByBusinessKeys(String reference, boolean aftercare) {
        if (aftercare) {
            insertRegisteredDebit();
        }
        assertThat(control.uuid()).isNotEqualTo(subject.uuid());
        assertThat(observer.update("""
                UPDATE events_payouts_history SET customer_no = ?, event_product_id = ? WHERE payout_id = ?
                """, "product".equals(reference) ? control.credit() : subject.credit(),
                "customer".equals(reference) ? control.id() : subject.id(), control.id())).isOne();
        assertPreserved("N03-T01-T03 " + reference + " aftercare=" + aftercare,
                aftercare ? subject.cleanup()::cleanAfterSyntheticEntries : subject.cleanup()::clean);
    }

    /** 정리 시작 전에 외부 이력을 수정한 트랜잭션이 커밋하면 정리는 최신 참조를 읽고 전체 거부한다. */
    @Test
    void waitsForConcurrentExternalHistoryUpdateAndPreservesEvidence() throws Exception {
        var subjectBefore = snapshot(subject);
        var controlBefore = snapshot(control);
        try (var writer = mysql.source(TestMysql.PORT, false).getConnection();
             var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            writer.setAutoCommit(false);
            try {
                try (var update = writer.prepareStatement("""
                        UPDATE events_payouts_history SET customer_no = ?, event_product_id = ? WHERE payout_id = ?
                        """)) {
                    update.setString(1, subject.credit());
                    update.setLong(2, subject.id());
                    update.setLong(3, control.id());
                    assertThat(update.executeUpdate()).isOne();
                }
                var cleanup = threads.submit(subject.cleanup()::clean);
                mysql.awaitLockWait("events_payouts_history", "PRIMARY");
                assertThat(cleanup).isNotDone();
                writer.commit();
                assertThatThrownBy(() -> cleanup.get(10, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(DataIntegrityViolationException.class)
                        .hasStackTraceContaining("외부 지급 이력에서 소유 고객 또는 상품을 참조합니다");
            } finally {
                writer.rollback();
            }
        }
        var controlAfter = snapshot(control);
        assertThat(snapshot(subject)).isEqualTo(subjectBefore);
        assertThat(controlAfter.subList(0, 5)).isEqualTo(controlBefore.subList(0, 5));
        assertThat(controlAfter.get(5)).singleElement().satisfies(history -> {
            assertThat(history.get(9)).isEqualTo(subject.credit());
            assertThat(history.get(10)).isEqualTo(subject.id());
        });
        assertThat(controlAfter.getLast()).isEqualTo(controlBefore.getLast());
        System.out.println("N03-T04 update subjectBefore=" + subjectBefore + " subjectAfter=" + snapshot(subject)
                + " controlBefore=" + controlBefore + " controlAfter=" + controlAfter);
    }

    /** 최초 DELETE 직전에도 새 외부 이력 INSERT가 대기한다. 수명 종료 후에는 대기한 쓰기를 롤백한다. */
    @Test
    void blocksNewExternalHistoryUntilCleanupEnds() throws Exception {
        var beforeDelete = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        useFaultingWriter((connection, method, args) -> {
            if ("prepareStatement".equals(method) && args[0] instanceof String sql
                    && sql.startsWith("DELETE FROM events_payouts_history")) {
                beforeDelete.countDown();
                await(release);
            }
        });
        var controlBefore = snapshot(control);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var cleanup = threads.submit(subject.cleanup()::clean);
            try {
                await(beforeDelete);
                var inserted = threads.submit(() -> {
                    try (var writer = mysql.source(TestMysql.PORT, false).getConnection()) {
                        writer.setAutoCommit(false);
                        try (var insert = writer.prepareStatement("""
                                INSERT INTO events_payouts_history (tran_date, payout_id, attempt_no, tran_uuid,
                                    tran_seq, tran_status, customer_no, event_product_id, payout_period_key,
                                    processed_by_type, processed_by_id, created_datetime, updated_datetime)
                                SELECT tran_date, payout_id, 1, UUID_TO_BIN(UUID()), 1, 'PROCESSING',
                                    ?, ?, payout_period_key, 'SYSTEM', 'N03', created_datetime, updated_datetime
                                FROM events_payouts WHERE payout_id = ?
                                """)) {
                            insert.setString(1, subject.credit());
                            insert.setLong(2, subject.id());
                            insert.setLong(3, control.id());
                            return insert.executeUpdate();
                        } finally {
                            writer.rollback();
                        }
                    }
                });
                mysql.awaitLockWait("events_payouts_history", "PRIMARY");
                assertThat(inserted).isNotDone();
                release.countDown();
                cleanup.get(10, TimeUnit.SECONDS);
                assertThat(inserted.get(10, TimeUnit.SECONDS)).isOne();
            } finally {
                release.countDown();
            }
        }
        assertThat(snapshot(subject)).allSatisfy(rows -> assertThat(rows).isEmpty());
        assertThat(snapshot(control)).isEqualTo(controlBefore);
        System.out.println("N03-T04 insert waited on PRIMARY until cleanup committed; writer rolled back");
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }

    private void useFaultingWriter(JdbcCall callback) {
        var source = new DelegatingDataSource(observer.getDataSource()) {
            @Override
            public Connection getConnection() throws SQLException {
                var delegate = super.getConnection();
                return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                        new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                            try {
                                Object result = method.invoke(delegate, args);
                                callback.after(delegate, method.getName(), args);
                                return result;
                            } catch (InvocationTargetException failure) {
                                throw failure.getCause();
                            }
                        });
            }
        };
        subject.cleanup().clean();
        subject = fixture(true, new JdbcTemplate(source));
    }

    @FunctionalInterface
    private interface JdbcCall {
        void after(Connection connection, String method, Object[] args) throws SQLException;
    }

    private void insertRegisteredDebit() {
        subject.cleanup().insertSyntheticEntry(subject.id(), subject.debit(), DATE, 1, "DEBIT", -100,
                subject.debit(), subject.uuid());
    }

    private void changeHistory(String statement, int sequence) {
        assertThat(observer.update(statement + " WHERE payout_id = ? AND tran_seq = ?", subject.id(), sequence))
                .isOne();
    }

    private void assertPreserved(String caseId, Runnable cleanup) {
        var before = List.of(snapshot(subject), snapshot(control));
        assertThatThrownBy(cleanup::run).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("Fixture 정리 거부");
        var after = List.of(snapshot(subject), snapshot(control));
        assertThat(after).isEqualTo(before);
        System.out.println(caseId + " before=" + before + " after=" + after);
    }

    private Fixture fixture(boolean payout) {
        return fixture(payout, observer);
    }

    private Fixture fixture(boolean payout, JdbcTemplate writer) {
        var cleanup = new CommittedFixtures(writer);
        var prefix = "N02" + UUID.randomUUID().toString().substring(0, 8) + UUID.randomUUID().toString().substring(0, 6);
        long id = ThreadLocalRandom.current().nextLong(1L << 32, 1L << 38);
        var fixture = new Fixture(cleanup, prefix + "D", prefix + "C", prefix + "X", id, UUID.randomUUID());
        cleanup.create(() -> {
            for (String key : fixture.accounts()) {
                writer.update("INSERT INTO customers VALUES (?, ?, 'ACTIVE', ?, ?)", key, DATE, STARTED, STARTED);
                writer.update("""
                        INSERT INTO accounts (account_no, customer_no, account_open_date, account_type, status,
                            balance, created_datetime, updated_datetime, version)
                        VALUES (?, ?, ?, 'DEMAND', 'ACTIVE', 1000, ?, ?, 0)
                        """, key, key, DATE, STARTED, STARTED);
                cleanup.accountInserted(key);
            }
            if (!payout) {
                return new CommittedFixtures.Owner(fixture.accounts(), null, null);
            }
            writer.update("""
                    INSERT INTO event_main VALUES (?, 'TEST', 'ATTENDANCE', 2026, 'N02', 'ACTIVE',
                        '2026-01-01', '2027-01-01', ?, 2000, ?, ?)
                    """, id, fixture.debit(), STARTED, STARTED);
            writer.update("""
                    INSERT INTO event_products VALUES (?, ?, 'TEST', 'N02', 'ACTIVE', 'DAILY', 100, ?, ?)
                    """, id, id, STARTED, STARTED);
            writer.update("""
                    INSERT INTO events_payouts VALUES (?, ?, ?, ?, ?, ?, ?, UUID_TO_BIN(?),
                        ?, 100, 'PROCESSING', ?, NULL, ?, ?)
                    """, id, id, id, fixture.credit(), DATE.toString(), fixture.debit(), fixture.credit(),
                    fixture.uuid().toString(), DATE, STARTED, STARTED, STARTED);
            append(writer, fixture, fixture.uuid(), 1, 1, "PROCESSING", STARTED);
            return new CommittedFixtures.Owner(fixture.accounts(), id, id);
        });
        return fixture;
    }

    private Fixture retry(Fixture fixture, int attempt) {
        finish(fixture, "FAILED", 1);
        var next = new Fixture(fixture.cleanup(), fixture.debit(), fixture.credit(), fixture.other(),
                fixture.id(), UUID.randomUUID());
        observer.update("""
                UPDATE events_payouts SET payout_status = 'PROCESSING', tran_uuid = UUID_TO_BIN(?)
                WHERE payout_id = ?
                """, next.uuid().toString(), next.id());
        append(next, next.uuid(), attempt, 1, "PROCESSING", STARTED);
        return next;
    }

    private void finish(Fixture fixture, String state, int attempt) {
        String completedAt = "COMPLETED".equals(state) ? COMPLETED : null;
        observer.update("UPDATE events_payouts SET payout_status = ?, completed_datetime = ? WHERE payout_id = ?",
                state, completedAt, fixture.id());
        append(fixture, fixture.uuid(), attempt, 2, state, completedAt == null ? STARTED : completedAt);
    }

    private void append(Fixture fixture, UUID uuid, int attempt, int sequence, String state, String created) {
        append(observer, fixture, uuid, attempt, sequence, state, created);
    }

    private void append(JdbcTemplate writer, Fixture fixture, UUID uuid, int attempt, int sequence, String state,
                        String created) {
        assertThat(writer.update("""
                INSERT INTO events_payouts_history (tran_date, payout_id, attempt_no, tran_uuid, tran_seq,
                    tran_status, customer_no, event_product_id, payout_period_key, processed_by_type,
                    processed_by_id, created_datetime, updated_datetime)
                VALUES (?, ?, ?, UUID_TO_BIN(?), ?, ?, ?, ?, ?, 'SYSTEM', 'N02', ?, ?)
                """, DATE, fixture.id(), attempt, uuid.toString(), sequence, state, fixture.credit(), fixture.id(),
                DATE.toString(), created, created)).isOne();
    }

    private void pair(Fixture fixture, UUID uuid) {
        entry(fixture.debit(), fixture.debit(), uuid, DATE, 1, "DEBIT", -100);
        entry(fixture.credit(), fixture.credit(), uuid, DATE, 1, "CREDIT", 100);
    }

    private void entry(String account, String owner, UUID uuid, LocalDate date, int seq, String type, long amount) {
        assertThat(observer.update("""
                INSERT INTO account_entries (account_no, tran_date, tran_seq, tran_type, tran_amount,
                    customer_no, tran_uuid, created_datetime, updated_datetime)
                VALUES (?, ?, ?, ?, ?, ?, UUID_TO_BIN(?), ?, ?)
                """, account, date, seq, type, amount, owner, uuid.toString(), STARTED, STARTED)).isOne();
    }

    private List<List<List<Object>>> snapshot(Fixture fixture) {
        var keys = fixture.accounts().toArray();
        long id = fixture.id();
        return List.of(
                observer.query("SELECT * FROM customers WHERE customer_no IN (?, ?, ?) ORDER BY customer_no",
                        this::row, keys),
                observer.query("SELECT * FROM accounts WHERE account_no IN (?, ?, ?) ORDER BY account_no",
                        this::row, keys),
                observer.query("SELECT * FROM event_main WHERE event_id = ?", this::row, id),
                observer.query("SELECT * FROM event_products WHERE event_id = ?", this::row, id),
                observer.query("SELECT * FROM events_payouts WHERE event_id = ?", this::row, id),
                observer.query("""
                        SELECT * FROM events_payouts_history WHERE payout_id = ? ORDER BY payout_history_id
                        """, this::row, id),
                observer.query("""
                        SELECT * FROM account_entries WHERE account_no IN (?, ?, ?) OR tran_uuid = UUID_TO_BIN(?)
                            OR tran_uuid IN (SELECT tran_uuid FROM events_payouts_history WHERE payout_id = ?)
                        ORDER BY entry_id
                        """, this::row, fixture.debit(), fixture.credit(), fixture.other(), fixture.uuid().toString(), id));
    }

    private List<Object> row(ResultSet result, int index) throws SQLException {
        var row = new ArrayList<>();
        for (int column = 1; column <= result.getMetaData().getColumnCount(); column++) {
            Object value = result.getObject(column);
            row.add(value instanceof byte[] binary ? HexFormat.of().formatHex(binary) : value);
        }
        return row;
    }

    private record Fixture(CommittedFixtures cleanup, String debit, String credit, String other, long id, UUID uuid) {
        List<String> accounts() { return List.of(debit, credit, other); }
    }
}
