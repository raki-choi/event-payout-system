package com.portfolio.payout.testsupport;

import com.portfolio.payout.EventPayoutSystemApplication;
import com.portfolio.payout.event.domain.EventPayout;
import com.portfolio.payout.event.domain.EventPayoutHistory;
import com.portfolio.payout.event.repository.EventPayoutHistoryRepository;
import com.portfolio.payout.event.repository.EventPayoutRepository;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 증거 보존 스키마와 일반 스키마에서 실제 업무 Repository의 범용 조회를 비교한다. */
@IsolatedMysqlTest
@SpringBootTest
@Transactional
class EvidenceMysqlIsolationIntegrationTest {

    private static final LocalDate DATE = LocalDate.of(2026, 11, 28);
    private static final LocalDateTime STARTED = DATE.atTime(1, 0);
    private static final LocalDateTime BEFORE = DATE.plusDays(2).atStartOfDay();

    @Autowired TestMysql ordinary;
    @Autowired JdbcTemplate ordinaryPool;
    @Autowired EventPayoutRepository ordinaryPayouts;
    @Autowired EventPayoutHistoryRepository ordinaryHistory;

    /**
     * 보존 행과 정상 대조군을 두 순서로 생성한다. 같은 서버 안에서 별도 스키마·계정·풀을 사용하며,
     * 상품 필터가 없는 만료 지급 및 날짜·상태 이력 조회는 일반 DB의 기존 결과와 대조군만 읽어야 한다.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void keepsPreservedRowsOutOfOrdinaryRepositoryQueriesInBothOrders(boolean evidenceFirst) {
        String group = evidenceFirst ? "probea" : "probeb";
        var before = readCandidates(ordinaryPayouts, ordinaryHistory);
        assertThat(before.stale()).isEmpty();
        assertThat(before.history()).isEmpty();
        var ordinaryUuid = UUID.randomUUID();
        var retainedUuid = UUID.randomUUID();
        if (!evidenceFirst) {
            seed(ordinaryPool, ordinaryUuid, false);
            assertOrdinary(before, ordinaryUuid);
        }
        try (var context = new SpringApplicationBuilder(EventPayoutSystemApplication.class,
                TestMysqlConfiguration.class).profiles("test").web(WebApplicationType.NONE)
                .properties("spring.main.banner-mode=off").run("--payout.test.evidence-group=" + group)) {
            var isolated = context.getBean(TestMysql.class);
            var isolatedPool = context.getBean(JdbcTemplate.class);
            assertThat(ordinaryPool.queryForObject("SELECT DATABASE()", String.class)).isEqualTo(ordinary.schema());
            assertThat(isolatedPool.queryForObject("SELECT DATABASE()", String.class)).isEqualTo(isolated.schema())
                    .isNotEqualTo(ordinary.schema());
            assertThat(isolated.directJdbc().queryForObject("SELECT @@server_uuid", String.class))
                    .isEqualTo(ordinary.directJdbc().queryForObject("SELECT @@server_uuid", String.class));
            assertThatThrownBy(() -> isolatedPool.queryForObject(
                    "SELECT COUNT(*) FROM " + ordinary.schema() + ".customers", Long.class))
                    .isInstanceOf(DataAccessException.class);
            assertThatThrownBy(() -> ordinaryPool.queryForObject(
                    "SELECT COUNT(*) FROM " + isolated.schema() + ".customers", Long.class))
                    .isInstanceOf(DataAccessException.class);

            seed(isolatedPool, retainedUuid, true);
            var isolatedRows = readCandidates(context.getBean(EventPayoutRepository.class),
                    context.getBean(EventPayoutHistoryRepository.class));
            assertThat(isolatedRows.stale()).containsExactly(retainedUuid);
            assertThat(isolatedRows.history()).containsExactly(retainedUuid);
            assertThat(isolatedPool.queryForList("""
                    SELECT payout_status, completed_datetime FROM events_payouts WHERE tran_uuid = UUID_TO_BIN(?)
                    """, retainedUuid.toString())).singleElement().satisfies(row -> {
                assertThat(row).containsEntry("payout_status", "PROCESSING");
                assertThat(row.get("completed_datetime")).isNotNull();
            });

            if (evidenceFirst) {
                assertThat(readCandidates(ordinaryPayouts, ordinaryHistory)).isEqualTo(before);
                seed(ordinaryPool, ordinaryUuid, false);
            }
            assertOrdinary(before, ordinaryUuid);
            System.out.println("N04-T01-T03 schema=" + isolated.schema() + " evidenceFirst=" + evidenceFirst
                    + " retained=" + retainedUuid + " ordinary=" + ordinaryUuid
                    + " isolatedRows=" + isolatedRows + " ordinaryRows=" + readCandidates(ordinaryPayouts, ordinaryHistory));
        }
        // 닫힌 보존 컨텍스트의 풀과 일반 풀은 독립적이다.
        assertThat(ordinaryPool.queryForObject("SELECT DATABASE()", String.class)).isEqualTo(ordinary.schema());
        assertOrdinary(before, ordinaryUuid);
    }

    private void assertOrdinary(Candidates before, UUID ordinaryUuid) {
        var observed = readCandidates(ordinaryPayouts, ordinaryHistory);
        assertThat(observed.stale()).containsExactlyInAnyOrderElementsOf(
                java.util.stream.Stream.concat(before.stale().stream(), java.util.stream.Stream.of(ordinaryUuid)).toList());
        assertThat(observed.history()).containsExactlyInAnyOrderElementsOf(
                java.util.stream.Stream.concat(before.history().stream(), java.util.stream.Stream.of(ordinaryUuid)).toList());
    }

    private static Candidates readCandidates(EventPayoutRepository payouts, EventPayoutHistoryRepository history) {
        return new Candidates(payouts.findByPayoutStatusAndProcessingStartedDatetimeBefore("PROCESSING", BEFORE)
                .stream().map(EventPayout::getTranUuid).toList(),
                history.findByTranDateAndTranStatus(DATE, "PROCESSING").stream()
                        .map(EventPayoutHistory::getTranUuid).toList());
    }

    private static void seed(JdbcTemplate jdbc, UUID uuid, boolean malformed) {
        String prefix = "E" + uuid.toString().replace("-", "").substring(0, 15);
        String debit = prefix + "D";
        String credit = prefix + "C";
        for (String key : List.of(debit, credit)) {
            jdbc.update("INSERT INTO customers VALUES (?, ?, 'ACTIVE', ?, ?)", key, DATE, STARTED, STARTED);
            jdbc.update("""
                    INSERT INTO accounts (account_no, customer_no, account_open_date, account_type, status,
                        balance, created_datetime, updated_datetime, version)
                    VALUES (?, ?, ?, 'DEMAND', 'ACTIVE', 1000, ?, ?, 0)
                    """, key, key, DATE, STARTED, STARTED);
        }
        long id = java.util.concurrent.ThreadLocalRandom.current().nextLong(1L << 32, 1L << 38);
        jdbc.update("""
                INSERT INTO event_main VALUES (?, 'TEST', 'ATTENDANCE', 2026, 'N04', 'ACTIVE',
                    '2026-01-01', '2027-01-01', ?, 2000, ?, ?)
                """, id, debit, STARTED, STARTED);
        jdbc.update("""
                INSERT INTO event_products VALUES (?, ?, 'TEST', 'N04', 'ACTIVE', 'DAILY', 100, ?, ?)
                """, id, id, STARTED, STARTED);
        jdbc.update("""
                INSERT INTO events_payouts VALUES (?, ?, ?, ?, ?, ?, ?, UUID_TO_BIN(?),
                    ?, 100, 'PROCESSING', ?, ?, ?, ?)
                """, id, id, id, credit, DATE.toString(), debit, credit, uuid.toString(), DATE,
                STARTED, malformed ? STARTED : null, STARTED, STARTED);
        jdbc.update("""
                INSERT INTO events_payouts_history (tran_date, payout_id, attempt_no, tran_uuid, tran_seq,
                    tran_status, customer_no, event_product_id, payout_period_key, processed_by_type,
                    processed_by_id, created_datetime, updated_datetime)
                VALUES (?, ?, 1, UUID_TO_BIN(?), 1, 'PROCESSING', ?, ?, ?, 'SYSTEM', 'N04', ?, ?)
                """, DATE, id, uuid.toString(), credit, id, DATE.toString(), STARTED, STARTED);
    }

    private record Candidates(List<UUID> stale, List<UUID> history) {}
}
