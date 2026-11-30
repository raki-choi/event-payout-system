package com.portfolio.payout.event.service;

import com.portfolio.payout.testsupport.CommittedFixtures;
import com.portfolio.payout.testsupport.IsolatedMysqlTest;
import com.portfolio.payout.testsupport.TestMysql;
import com.portfolio.payout.event.domain.EventPayoutHistory;
import com.portfolio.payout.event.repository.EventPayoutHistoryRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static com.portfolio.payout.event.service.PayoutClaimResult.Outcome.CLAIMED;
import static com.portfolio.payout.event.service.PayoutClaimResult.Outcome.EXISTING;
import static com.portfolio.payout.event.service.PayoutClaimResult.Outcome.OUTCOME_PENDING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Step 7-1 TX1을 MySQL에서 검증한다. 시간과 난수 입력 또는 장애 지점은 Mock과 Spy로 제어하며, 마스터·이력의 커밋과 롤백은 트랜잭션 외부의
 * 독립 DB 연결에서 확인한다. 실행 서비스를 Mock으로 대체해 실제 이체 없이 TX1의 응답과 원장을 확인한다.
 */
@IsolatedMysqlTest
@Execution(ExecutionMode.SAME_THREAD)
@SpringBootTest
@TestPropertySource(properties = "payout.test.evidence-group=tx1")
class EventPayoutClaimIntegrationTest {

    private static final long MAX_AMOUNT = 500;
    private static final String RECEPTION = "2026-11-24T03:00:00Z";

    @Autowired ApplicationContext context;
    EventPayoutService service;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @PersistenceContext EntityManager entityManager;

    @MockitoBean Clock payoutClock;
    @MockitoBean SecureRandom payoutRandom;
    @MockitoBean PayoutExecutionService payoutExecution;
    @MockitoSpyBean EventPayoutHistoryRepository histories;

    JdbcTemplate observer;
    String customer;
    String funder;
    String debit;
    String first;
    String second;
    String inactive;
    long eventId;
    long productId;

    @Autowired TestMysql testMysql;
    private CommittedFixtures fixtures;

    @BeforeEach
    void setUp() {
        when(payoutExecution.execute(any(), any())).thenAnswer(invocation -> invocation.getArgument(0));
        observer = testMysql.directJdbc();
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        customer = "TC" + suffix;
        funder = "TF" + suffix;
        debit = "D-" + suffix;
        first = "A10-" + suffix;
        second = "A2-" + suffix;
        inactive = "A00-" + suffix;
        fixtures = new CommittedFixtures(jdbc);
        fixtures.create(() -> {
            insertCustomer(customer);
            insertCustomer(funder);
            insertAccount(debit, funder, "ACTIVE", 10000);
            insertAccount(second, customer, "ACTIVE", 500);
            insertAccount(inactive, customer, "INACTIVE", 500);
            insertAccount(first, customer, "ACTIVE", 500);
            insertAccount("A0-" + suffix, funder, "ACTIVE", 500);

            var key = new GeneratedKeyHolder();
            jdbc.update(connection -> {
                var statement = connection.prepareStatement("""
                        INSERT INTO event_main (
                            event_dept_code, event_type, event_year, event_name, event_status,
                            event_start_datetime, event_end_datetime, event_account,
                            event_amount, created_datetime, updated_datetime
                        ) VALUES ('TEST', 'CASH', 2026, '일일 캐시 지급 이벤트', 'ACTIVE',
                            '2026-11-01 00:00:00', '2026-12-31 14:59:00', ?, 0,
                            UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                        """, Statement.RETURN_GENERATED_KEYS);
                statement.setString(1, debit);
                return statement;
            }, key);
            eventId = Objects.requireNonNull(key.getKey()).longValue();
            var productKey = new GeneratedKeyHolder();
            jdbc.update(connection -> {
                var statement = connection.prepareStatement("""
                        INSERT INTO event_products (
                            event_id, product_code, product_name, product_status, payout_cycle,
                            payout_max_amount, created_datetime, updated_datetime
                        ) VALUES (?, 'TX1', '일일캐시', 'ACTIVE', 'DAILY', ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                        """, Statement.RETURN_GENERATED_KEYS);
                statement.setLong(1, eventId);
                statement.setLong(2, MAX_AMOUNT);
                return statement;
            }, productKey);
            productId = Objects.requireNonNull(productKey.getKey()).longValue();
        });
        service = PayoutFixtureRequests.forProduct(context, productId);
        receiveAt(RECEPTION);
    }

    /**
     * <p><strong>목적</strong> MySQL 서버와 애플리케이션 JDBC 세션, JVM의 UTC 환경을 확인한다.</p>
     * <p><strong>검증 배경</strong> 운영 전역 설정과 연결 세션의 시간대가 다르면 감사 일시나 일자 해석이 어긋날 수 있다.</p>
     * <p><strong>사전 조건</strong> 검증 DB에 연결된 JdbcTemplate으로 시간대 변수와 두 시각 함수를 같은 SQL에서 조회한다.</p>
     * <p><strong>기대 결과</strong> 서버 시스템 UTC, 전역 +00:00, 세션 UTC 또는 +00:00이며 NOW(6)과 UTC_TIMESTAMP(6)가
     * 같고 JVM 기본도 UTC다.</p>
     * <p><strong>정합성 위험</strong> 감사 기록의 시각이 변환되거나 업무일 경계 분석에서 다른 기준을 적용할 수 있다.</p>
     */
    @Test
    void serverAndJdbcSessionAreUtc() {
        Map<String, Object> observation = jdbc.queryForMap("""
                SELECT @@system_time_zone AS system_zone, @@global.time_zone AS global_zone,
                       @@session.time_zone AS session_zone, CAST(NOW(6) AS CHAR) AS db_now,
                       CAST(UTC_TIMESTAMP(6) AS CHAR) AS utc_now
                """);
        assertThat(observation.get("system_zone")).isEqualTo("UTC");
        assertThat(observation.get("global_zone")).isEqualTo("+00:00");
        assertThat(observation.get("session_zone")).isIn("+00:00", "UTC");
        assertThat(observation.get("db_now")).isEqualTo(observation.get("utc_now"));
        assertThat(ZoneId.systemDefault().normalized()).isEqualTo(ZoneOffset.UTC);
        System.out.println("UTC verification via configured JDBC: " + observation);
    }

    /**
     * <p><strong>목적</strong> TX1 독립 커밋과 마감 후 동일 업무키 재조회에서 최초 금액·UUID 보존을 검증한다.</p>
     * <p><strong>검증 배경</strong> UTC와 KST 날짜가 다른 접수에서도 같은 KST 업무일을 다시 요청하면 이중 선점하면 안 된다.</p>
     * <p><strong>사전 조건</strong> UTC 11월 23일 15시와 난수 반환값 74를 고정하고 ACTIVE 고객으로 선점한 뒤 같은 KST 업무일 마감
     * 시각으로 재요청한다.</p>
     * <p><strong>기대 결과</strong> 독립 연결에서 75원 PROCESSING 마스터 및 최초 이력과 UTC 일시·계좌를 확인한다. 두 번째는 같은 업무 건의
     * EXISTING이고 추첨 총 1회, 이체 0건이다.</p>
     * <p><strong>정합성 위험</strong> 날짜 혼용이나 재추첨으로 같은 날 여러 후보 금액이 생기거나 이력이 다른 건을 가리킬 수 있다.</p>
     */
    @Test
    void commitsMasterAndFirstHistoryAndReturnsExistingWithoutRedrawing() {
        // Given. UTC 날짜와 KST 업무일이 다른 접수 시각과 난수를 제어한다.
        receiveAt("2026-11-23T15:00:00.123456Z");
        when(payoutRandom.nextLong(MAX_AMOUNT)).thenReturn(74L);

        // When. 오케스트레이터를 호출해 REQUIRES_NEW 선점 트랜잭션을 종료한다.
        var result = service.requestCheckIn(customer);
        // Then. 독립 DB 연결에서 UUID·기간키·이력과 UTC 처리일시를 대조한다.
        assertClaim(result, "2026-11-24", 75);
        Map<String, Object> payout = observer.queryForMap("""
                SELECT debit_account_no, credit_account_no, CAST(created_datetime AS CHAR) AS created,
                       CAST(processing_started_datetime AS CHAR) AS started
                FROM events_payouts WHERE payout_id = ?
                """, result.payoutId());
        assertThat(payout).containsEntry("debit_account_no", debit).containsEntry("credit_account_no", first);
        assertThat(payout.get("created")).isEqualTo("2026-11-23 15:00:00.123456");
        assertThat(payout.get("started")).isEqualTo(payout.get("created"));
        assertThat(observer.queryForObject("""
                SELECT CAST(created_datetime AS CHAR) FROM events_payouts_history WHERE payout_id = ?
                """, String.class, result.payoutId())).isEqualTo(payout.get("created"));
        verify(payoutClock, times(1)).instant();

        // When. 같은 KST 업무일의 마감 시각으로 옮겨 동일 업무키를 재요청한다.
        receiveAt("2026-11-24T14:56:00Z");
        var existing = service.requestCheckIn(customer);
        assertThat(existing.outcome()).isEqualTo(EXISTING);
        assertThat(existing.payoutId()).isEqualTo(result.payoutId());
        assertThat(existing.tranUuid()).isEqualTo(result.tranUuid());
        assertThat(existing.tranDate()).isEqualTo(result.tranDate());
        assertThat(existing.payoutAmount()).isEqualTo(75L);
        assertThat(existing.payoutStatus()).isEqualTo("PROCESSING");
        assertThat(existing.reconciliation().payoutStatus()).isEqualTo("FAILED");
        // Then. 만료된 기존 시도만 TX4가 종결하고 추첨은 최초 한 번만 실행된다.
        verify(payoutRandom, times(1)).nextLong(MAX_AMOUNT);
        assertNoTransfer();
    }

    /**
     * <p><strong>목적</strong> KST 접수 마감·자정과 이벤트 시작 조건을 여러 UTC 입력으로 확인한다.</p>
     * <p><strong>검증 배경</strong> 처리일시의 UTC 날짜를 지급 업무일로 사용하면 일일 선점 범위가 바뀔 수 있다.</p>
     * <p><strong>사전 조건</strong> 시작 직전·시각, KST 자정, 마감 직전·시각과 그 이후의 입력을 각각 고정한다.</p>
     * <p><strong>기대 결과</strong> 허용 사례는 지정 KST 기간키·거래일의 마스터와 최초 이력을 커밋하고 거부 사례는 추첨·쓰기 없이 예외가 발생한다.
     * 모든 사례에서 이체가 없음을 확인한다.</p>
     * <p><strong>정합성 위험</strong> 경계 직전 요청이 부당하게 거절되거나 업무일 중복 지급 후보가 생길 수 있다.</p>
     */
    @ParameterizedTest
    @CsvSource({
            "2026-11-23T15:00:00Z,2026-11-24,true",
            "2026-11-24T14:55:59.999999Z,2026-11-24,true",
            "2026-11-24T14:56:00Z,2026-11-24,false",
            "2026-11-24T14:59:59.999999Z,2026-11-24,false",
            "2026-11-24T15:00:00Z,2026-11-25,true",
            "2026-11-01T00:00:00Z,2026-11-01,true",
            "2026-10-31T23:59:59.999999Z,2026-11-01,false",
            "2026-12-31T14:59:00Z,2026-12-31,false"
    })
    void enforcesKstReceptionWindowAndEventStart(String instant, String businessDate, boolean accepted) {
        // Given. 매개변수마다 서버 Clock을 고정해 UTC 접수 시각을 재현한다.
        receiveAt(instant);
        // When. 선점 요청을 실행하고 각 입력에 지정된 허용 또는 거절 결과를 확인한다.
        if (accepted) {
            assertClaim(service.requestCheckIn(customer), businessDate, 1);
        } else {
            assertRejectedWithoutWrites();
        }
        // Then. 양쪽 경로에서 TX1의 결과가 실제 이체로 이어지지 않았는지 확인한다.
        assertNoTransfer();
    }

    /**
     * <p><strong>목적</strong> 일일 접수창이 열려 있어도 이벤트 종료 시각은 포함하지 않는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 일일 마감과 이벤트 자체 만료는 독립적으로 충족해야 하는 조건이다.</p>
     * <p><strong>사전 조건</strong> DB 이벤트 종료를 일일 접수창 안으로 옮기고 종료 시각 및 1마이크로초 전 접수로 각각 호출한다.</p>
     * <p><strong>기대 결과</strong> 종료 시각 요청은 추첨과 쓰기 없이 거절되고 직전 요청은 PROCESSING과 최초 이력을 커밋한다. 이체는
     * 없다.</p>
     * <p><strong>정합성 위험</strong> 종료된 이벤트가 지급을 선점하거나 정상 종료 직전 요청이 누락될 수 있다.</p>
     */
    @Test
    void eventEndIsExclusiveEvenWhenDailyWindowIsStillOpen() {
        jdbc.update("UPDATE event_main SET event_end_datetime = '2026-11-25 01:00:00' WHERE event_id = ?", eventId);
        receiveAt("2026-11-25T01:00:00Z");
        assertRejectedWithoutWrites();
        receiveAt("2026-11-25T00:59:59.999999Z");
        assertClaim(service.requestCheckIn(customer), "2026-11-25", 1);
        assertNoTransfer();
    }

    /**
     * <p><strong>목적</strong> 지급 자격이 없는 고객·계좌 또는 이벤트·상품 구성에서 선점을 거절하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 원장에 선점을 남기기 전에 고객과 상품의 운영 조건을 지켜야 한다.</p>
     * <p><strong>사전 조건</strong> 나머지 조건을 유지하고 비활성 고객, 활성 계좌 없음, 중지 이벤트, 비활성 상품, MONTHLY를 각각
     * 적용한다.</p>
     * <p><strong>기대 결과</strong> IllegalArgumentException이 발생하며 추첨·마스터·이력·계좌원장 기록이 없고 잔액이 유지된다.</p>
     * <p><strong>정합성 위험</strong> 지급 조건을 충족하지 않는 요청이 후속 지급 후보가 될 수 있다.</p>
     */
    @ParameterizedTest
    @ValueSource(strings = {"INACTIVE_CUSTOMER", "NO_ACTIVE_ACCOUNT",
            "PAUSED_EVENT", "INACTIVE_PRODUCT", "MONTHLY_PRODUCT"})
    void rejectsIneligibleRequests(String kind) {
        switch (kind) {
            case "INACTIVE_CUSTOMER" ->
                    jdbc.update("UPDATE customers SET status = 'SUSPENDED' WHERE customer_no = ?", customer);
            case "NO_ACTIVE_ACCOUNT" ->
                    jdbc.update("UPDATE accounts SET status = 'INACTIVE', version = version + 1 WHERE customer_no = ?", customer);
            case "PAUSED_EVENT" ->
                    jdbc.update("UPDATE event_main SET event_status = 'PAUSED' WHERE event_id = ?", eventId);
            case "INACTIVE_PRODUCT" ->
                    jdbc.update("UPDATE event_products SET product_status = 'INACTIVE' WHERE event_product_id = ?", productId);
            case "MONTHLY_PRODUCT" ->
                    jdbc.update("UPDATE event_products SET payout_cycle = 'MONTHLY' WHERE event_product_id = ?", productId);
            default -> throw new AssertionError(kind);
        }
        assertRejectedWithoutWrites();
        assertNoTransfer();
    }

    /**
     * <p><strong>목적</strong> 이벤트 출금계좌 설정이 표기 차이에도 수취계좌와 같은 DB 행이면 거절되는지 확인한다.</p>
     * <p><strong>검증 배경</strong> Java 문자열과 MySQL의 대소문자·악센트 비구분 비교 기준이 다를 수 있다.</p>
     * <p><strong>사전 조건</strong> 수취계좌와 동일한 표기, 소문자 차이, 악센트 차이의 세 설정값을 저장하고 표시 문자열이 그대로 남아 있는지
     * 읽는다.</p>
     * <p><strong>기대 결과</strong> 동일 계좌 예외 메시지가 반환되고 추첨·지급 마스터·이력·계좌원장 변경 없이 잔액이 유지된다.</p>
     * <p><strong>정합성 위험</strong> 같은 자금 계좌에 대한 지급이 선점되면 후속 이체에서 실제 자금 이동과 지급 상태가 어긋날 수 있다.</p>
     */
    @ParameterizedTest
    @ValueSource(strings = {"A", "a", "Á"})
    void rejectsDebitAccountThatResolvesToTheSelectedCreditAccount(String prefix) {
        // Given. 같은 계좌 PK를 참조하는 설정값의 표시 문자열 차이를 DB에 유지한다.
        String configuredDebit = prefix + first.substring(1);
        jdbc.update("UPDATE event_main SET event_account = ? WHERE event_id = ?", configuredDebit, eventId);
        assertThat(observer.queryForObject("SELECT event_account FROM event_main WHERE event_id = ?",
                String.class, eventId)).isEqualTo(configuredDebit);

        // When. 실제 MySQL을 거치는 출금 PK 해석과 수취 PK 비교로 선점 요청을 거절한다.
        assertThatThrownBy(() -> service.requestCheckIn(customer))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("출금계좌와 수취계좌는 달라야 합니다.");
        // Then. 추첨과 세 원장 쓰기가 없고 잔액도 유지되는지 확인한다.
        verifyNoInteractions(payoutRandom);
        assertNoPayout();
        assertNoTransfer();
    }

    /**
     * <p><strong>목적</strong> 별칭으로 설정된 이벤트 출금계좌의 실제 PK가 지급 마스터에 저장되는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 후속 이체의 계좌 잠금 순서와 원장 연결에는 DB에 저장된 일관된 계좌 식별값이 필요하다.</p>
     * <p><strong>사전 조건</strong> 수취계좌와 다른 출금계좌의 소문자 별칭을 이벤트 설정에 저장한다.</p>
     * <p><strong>기대 결과</strong> 독립 연결에서 실제 출금 PK와 기존 수취 PK가 담긴 지급 마스터·최초 이력이 보이고 자금 이체는 없다.</p>
     * <p><strong>정합성 위험</strong> 별칭이 기록에 남으면 계좌 비교와 잠금 순서가 실제 PK 기준에서 어긋날 수 있다.</p>
     */
    @Test
    void storesActualDebitAccountPrimaryKeyWhenAccountsAreDistinct() {
        String configuredDebit = "d" + debit.substring(1);
        jdbc.update("UPDATE event_main SET event_account = ? WHERE event_id = ?", configuredDebit, eventId);

        var result = service.requestCheckIn(customer);

        assertClaim(result, "2026-11-24", 1);
        assertThat(observer.queryForMap("""
                SELECT debit_account_no, credit_account_no FROM events_payouts WHERE payout_id = ?
                """, result.payoutId())).containsEntry("debit_account_no", debit)
                .containsEntry("credit_account_no", first);
        assertNoTransfer();
    }

    /**
     * <p><strong>목적</strong> 난수 하한·상한과 Long.MAX_VALUE 경계의 금액 저장을 확인한다.</p>
     * <p><strong>검증 배경</strong> 0부터 시작하는 난수값을 1원부터의 확정액으로 바꿀 때 범위나 오버플로 오류를 피해야 한다.</p>
     * <p><strong>사전 조건</strong> 상한 1, 500, Long.MAX_VALUE와 제어된 난수값을 DB와 Mock에 설정한다.</p>
     * <p><strong>기대 결과</strong> 지정 상한의 bounded 난수 API를 1회 호출하고 기대 금액을 DB에 커밋한다. 잔액·계좌원장 변경은 없다.</p>
     * <p><strong>정합성 위험</strong> 0원이나 상한 초과 금액이 확정되거나 오버플로로 정상 지급이 거절될 수 있다. 난수 분포는 측정하지 않는다.</p>
     */
    @ParameterizedTest
    @CsvSource({"1,0,1", "500,0,1", "500,499,500",
            "9223372036854775807,9223372036854775806,9223372036854775807"})
    void storesBoundedDrawWithoutOverflow(long maximum, long draw, long amount) {
        jdbc.update("UPDATE event_products SET payout_max_amount = ? WHERE event_product_id = ?", maximum, productId);
        when(payoutRandom.nextLong(maximum)).thenReturn(draw);
        assertClaim(service.requestCheckIn(customer), "2026-11-24", amount);
        verify(payoutRandom, times(1)).nextLong(maximum);
        assertNoTransfer();
    }

    /**
     * <p><strong>목적</strong> NEVER 외부 서비스가 활성 트랜잭션이 있는 호출을 거절하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> TX1은 호출자의 성공·실패와 독립적인 경계로 시작해야 한다.</p>
     * <p><strong>사전 조건</strong> TransactionTemplate으로 상위 트랜잭션을 열고 선점 진입점을 호출한다.</p>
     * <p><strong>기대 결과</strong> IllegalTransactionStateException이 발생하고 추첨·마스터·이력·계좌원장이 없으며 잔액은
     * 그대로다.</p>
     * <p><strong>정합성 위험</strong> 의도하지 않은 상위 거래에 선점 경계를 섞어 커밋의 귀속을 잘못 이해할 수 있다.</p>
     */
    @Test
    void neverRejectsAnAmbientTransactionBeforeDrawing() {
        var transaction = new TransactionTemplate(transactions);
        assertThatThrownBy(() -> transaction.execute(status -> service.requestCheckIn(customer)))
                .isInstanceOf(IllegalTransactionStateException.class);
        verifyNoInteractions(payoutRandom);
        assertNoPayout();
        assertNoTransfer();
    }

    /**
     * <p><strong>목적</strong> 합성 HISTORY UNIQUE 실패를 업무키 중복과 구분하며 마스터가 원복되는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 지급 이력 충돌을 기존 지급으로 처리하면 마스터와 이력의 불일치가 숨겨질 수 있다.</p>
     * <p><strong>사전 조건</strong> 마스터 INSERT 뒤 최초 이력 저장 Spy에 HISTORY 제약명과 코드 1062를 담은 예외를 주입한다.</p>
     * <p><strong>기대 결과</strong> 무결성 예외가 호출자에게 전파되고 한 번의 추첨 뒤 마스터·이력·계좌원장 행이 남지 않는다.</p>
     * <p><strong>정합성 위험</strong> 이력 실패를 성공 선점 또는 기존 지급으로 잘못 응답할 수 있다. 오류 코드와 제약명은 주입값이고 롤백 결과는 실제
     * DB를 읽는다.</p>
     */
    @Test
    void firstHistoryInsertFailureRollsBackMasterAndIsNotABusinessKeyCollision() {
        // Given. 오류 코드가 1062인 HISTORY 제약 예외를 Spy에 주입한다.
        var historyConstraint = new ConstraintViolationException("history unique failure",
                new SQLException("duplicate history", "23000", 1062), "uk_events_payouts_history_01");
        doThrow(new DataIntegrityViolationException("history constraint", historyConstraint))
                .when(histories).saveAndFlush(any(EventPayoutHistory.class));

        // When. 마스터 flush 이후 최초 이력 단계에서 예외가 전파되는지 확인한다.
        assertThatThrownBy(() -> service.requestCheckIn(customer)).isInstanceOf(DataIntegrityViolationException.class);
        // Then. Mock 호출 결과와 별도로 독립 DB 연결에서 실제 TX1 롤백을 확인한다.
        assertNoPayout();
        assertNoTransfer();
        verify(payoutRandom, times(1)).nextLong(MAX_AMOUNT);
    }

    /**
     * <p><strong>목적</strong> 실제 MySQL의 최초 이력 CHECK 실패 시 마스터 SQL도 롤백되는지 검증한다.</p>
     * <p><strong>검증 배경</strong> 마스터와 최초 이력은 함께 존재해야 장애 후 한 지급 건을 검증할 수 있다.</p>
     * <p><strong>사전 조건</strong> 최초 이력 저장 Spy가 같은 TX1에서 상태 INVALID인 이력 INSERT SQL을 실행한다.</p>
     * <p><strong>기대 결과</strong> 실제 3819가 전파되고 독립 DB 연결에서 마스터·이력이 없으며 잔액·계좌원장이 그대로다.</p>
     * <p><strong>정합성 위험</strong> 마스터만 커밋되면 올바른 최초 이력이 없는 선점이 후속 처리 대상으로 남을 수 있다.</p>
     */
    @Test
    void actualMysqlHistoryCheckFailureRollsBackMaster() {
        // Given. 이력 Repository Spy는 정상 이력 대신 잘못된 상태의 INSERT를 실행한다.
        doAnswer(invocation -> {
            EventPayoutHistory firstHistory = invocation.getArgument(0);
            jdbc.update("""
                    INSERT INTO events_payouts_history (
                        payout_id, tran_date, attempt_no, tran_uuid, tran_seq, tran_status,
                        customer_no, event_product_id, payout_period_key, processed_by_type, processed_by_id,
                        created_datetime, updated_datetime
                    )
                    SELECT payout_id, tran_date, 1, tran_uuid, 1, 'INVALID', customer_no,
                           event_product_id, payout_period_key, 'CUSTOMER', customer_no,
                           created_datetime, updated_datetime
                    FROM events_payouts WHERE payout_id = ?
                    """, firstHistory.getPayoutId());
            return firstHistory;
        }).when(histories).saveAndFlush(any(EventPayoutHistory.class));

        // When. 실제 DB CHECK가 발행한 3819가 호출자까지 전파되는지 확인한다.
        assertThatThrownBy(() -> service.requestCheckIn(customer))
                .isInstanceOf(DataAccessException.class)
                .rootCause().isInstanceOfSatisfying(SQLException.class,
                        exception -> assertThat(exception.getErrorCode()).isEqualTo(3819));
        // Then. 독립 연결에서 먼저 실행된 마스터 SQL도 롤백됐는지 확인한다.
        assertNoPayout();
        assertNoTransfer();
        verify(payoutRandom, times(1)).nextLong(MAX_AMOUNT);
    }

    /**
     * <p><strong>목적</strong> 실제 FK 위반을 업무키 UNIQUE 충돌과 다르게 처리하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 모든 무결성 예외를 중복으로 해석하면 존재하지 않는 계좌를 참조한 지급 실패가 숨겨진다.</p>
     * <p><strong>사전 조건</strong> 선정 후 마스터 저장 전에 난수 Mock을 통해 TX1 안에서 수취계좌를 삭제하도록 주입한다.</p>
     * <p><strong>기대 결과</strong> MySQL 1452가 호출자에 전파되고 삭제까지 롤백되어 계좌·잔액이 유지된다. 지급 마스터·이력·계좌원장은 남지
     * 않는다.</p>
     * <p><strong>정합성 위험</strong> 계좌 참조 오류를 정상 중복으로 응답하거나 롤백되지 않은 계좌 변경이 남을 수 있다.</p>
     */
    @Test
    void actualMysqlForeignKeyErrorIsNotTreatedAsDuplicate() {
        // Given. 수취계좌가 선정된 직후 같은 TX1의 테스트 SQL로 해당 계좌를 삭제한다.
        when(payoutRandom.nextLong(MAX_AMOUNT)).thenAnswer(invocation -> {
            jdbc.update("DELETE FROM accounts WHERE account_no = ?", first);
            return 0L;
        });

        // When. 마스터 저장에서 발생하는 실제 FK 오류 1452를 확인한다.
        assertThatThrownBy(() -> service.requestCheckIn(customer))
                .isInstanceOf(DataIntegrityViolationException.class)
                .rootCause().isInstanceOfSatisfying(SQLException.class,
                        exception -> assertThat(exception.getErrorCode()).isEqualTo(1452));
        // Then. 트랜잭션 경계 밖에서 지급 원장 행 부재와 삭제된 계좌의 원복을 관찰한다.
        assertNoPayout();
        assertNoTransfer();
    }

    /**
     * <p><strong>목적</strong> 동일 업무키의 독립 TX1 두 건 중 한 건만 커밋되는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 선행 조회만으로는 동시에 들어온 요청을 막기 어려우므로 DB UNIQUE가 경쟁을 끝내야 한다.</p>
     * <p><strong>사전 조건</strong> 두 스레드를 같은 추첨 단계에 맞추고 각 JDBC 세션의 READ-COMMITTED와 서로 다른 난수 입력을
     * 사용한다.</p>
     * <p><strong>기대 결과</strong> CLAIMED와 EXISTING이 각 한 건, UUID·확정액 동일, 독립 조회의 마스터·최초 이력은 각각 한 건이다.
     * 추첨은 2회, 이체는 없다.</p>
     * <p><strong>정합성 위험</strong> 승자와 패자가 다른 금액을 확정하거나 같은 업무키에서 복수 선점이 남을 수 있다.</p>
     */
    @Test
    void simultaneousCandidatesCommitOnlyOneAmountAndOneInitialHistory() throws Exception {
        // Given. 두 후보 모두 사전 조회를 통과해 난수 단계에 도달하도록 맞춘다.
        var sameDrawStage = new CyclicBarrier(2);
        var sequence = new AtomicLong();
        when(payoutRandom.nextLong(MAX_AMOUNT)).thenAnswer(invocation -> {
            assertThat(jdbc.queryForObject("SELECT @@session.transaction_isolation", String.class))
                    .isEqualTo("READ-COMMITTED");
            sameDrawStage.await(10, TimeUnit.SECONDS);
            return sequence.getAndIncrement();
        });
        // When. 같은 업무키의 두 호출을 각각의 REQUIRES_NEW에서 실행한다.
        try (var workers = Executors.newFixedThreadPool(2)) {
            var one = workers.submit(() -> service.requestCheckIn(customer));
            var two = workers.submit(() -> service.requestCheckIn(customer));
            var results = Stream.of(one.get(15, TimeUnit.SECONDS), two.get(15, TimeUnit.SECONDS)).toList();
            // Then. 승자의 커밋과 패자의 기존 결과가 같은 UUID와 금액을 가리키는지 대조한다.
            assertThat(results).extracting(PayoutClaimResult::outcome).containsExactlyInAnyOrder(CLAIMED, EXISTING);
            assertThat(results).extracting(PayoutClaimResult::tranUuid).containsOnly(results.getFirst().tranUuid());
            assertThat(results).extracting(PayoutClaimResult::payoutAmount).containsOnly(results.getFirst().payoutAmount());
            assertClaim(results.stream().filter(result -> result.outcome() == CLAIMED).findFirst().orElseThrow(),
                    "2026-11-24", results.getFirst().payoutAmount());
        }
        verify(payoutRandom, times(2)).nextLong(MAX_AMOUNT);
        assertNoTransfer();
    }

    /**
     * <p><strong>목적</strong> 선행 후보의 미커밋 마스터와 롤백이 후속 선점에 미치는 영향을 확인한다.</p>
     * <p><strong>검증 배경</strong> 실패한 TX1의 임시 마스터나 금액을 커밋된 지급 근거로 사용하면 안 된다.</p>
     * <p><strong>사전 조건</strong> 첫 스레드가 마스터 flush 뒤 이력 Spy에서 대기하는 동안 독립 연결로 비가시성을 확인하고 두 번째가 추첨에
     * 도달하면 첫 요청에 예외를 주입한다.</p>
     * <p><strong>기대 결과</strong> 선행 예외가 확인되고 후속 후보의 200원 PROCESSING 마스터·최초 이력만 커밋된다. 추첨 2회, 이체
     * 0건이다.</p>
     * <p><strong>정합성 위험</strong> 실패한 선점의 금액이 남거나 올바른 후속 후보가 선점하지 못할 수 있다. 두 번째 INSERT의 실제 잠금 대기는
     * 단언하지 않는다.</p>
     */
    @Test
    void anotherCandidateCanClaimAfterTheFirstInsertRollsBack() throws Exception {
        // Given. 선행 후보를 마스터 flush 이후의 이력 저장 지점에서 대기시킨다.
        var firstMasterWritten = new CountDownLatch(1);
        var otherReachedDraw = new CountDownLatch(1);
        var firstFailure = new DataIntegrityViolationException("injected before first history insert");
        doAnswer(invocation -> {
            if (Thread.currentThread().getName().equals("payout-first-candidate")) {
                firstMasterWritten.countDown();
                assertThat(otherReachedDraw.await(10, TimeUnit.SECONDS)).isTrue();
                throw firstFailure;
            }
            return persistHistory(invocation.getArgument(0));
        }).when(histories).saveAndFlush(any(EventPayoutHistory.class));
        when(payoutRandom.nextLong(MAX_AMOUNT)).thenAnswer(invocation -> {
            if (Thread.currentThread().getName().equals("payout-first-candidate")) {
                return 100L;
            }
            otherReachedDraw.countDown();
            return 199L;
        });

        try (var firstWorker = Executors.newSingleThreadExecutor(task -> new Thread(task, "payout-first-candidate"));
             var otherWorker = Executors.newSingleThreadExecutor()) {
            var firstResult = firstWorker.submit(() -> {
                assertThatThrownBy(() -> service.requestCheckIn(customer)).isSameAs(firstFailure);
            });
            assertThat(firstMasterWritten.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(observer.queryForObject("SELECT COUNT(*) FROM events_payouts WHERE customer_no = ?",
                    Integer.class, customer)).isZero();
            // When. 미커밋 마스터가 보이지 않음을 확인한 뒤 후속 후보를 시작하고 선행 예외를 주입한다.
            var otherResult = otherWorker.submit(() -> service.requestCheckIn(customer));
            firstResult.get(15, TimeUnit.SECONDS);
            // Then. 선행 트랜잭션 종료 뒤 후속 후보의 금액과 최초 이력이 커밋됐는지 독립 연결에서 확인한다.
            assertClaim(otherResult.get(15, TimeUnit.SECONDS), "2026-11-24", 200);
        }
        verify(payoutRandom, times(2)).nextLong(MAX_AMOUNT);
        assertNoTransfer();
    }

    /**
     * <p><strong>목적</strong> flush 후 COMMIT 직전 예외에서 재삽입 없이 보류하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> SQL이 실행됐다는 사실만으로 지급이 커밋되거나 실패 확정됐다고 판단할 수 없다.</p>
     * <p><strong>사전 조건</strong> 최초 이력 flush 뒤 Spring beforeCommit 콜백이 예외를 던지도록 주입한다.</p>
     * <p><strong>기대 결과</strong> 결과는 후보 UUID가 있는 OUTCOME_PENDING이며 지급 ID가 없고, 독립 조회에서 마스터·이력·계좌원장 행이
     * 없다.</p>
     * <p><strong>정합성 위험</strong> 불명확한 결과에 즉시 재삽입하거나 커밋 여부를 잘못 전달할 수 있다. 실제 소켓 단절은 주입하지 않는다.</p>
     */
    @Test
    void exceptionAfterFlushButBeforeCommitReturnsPendingWithoutReinsert() {
        // Given. 마스터와 이력 SQL의 flush 후 beforeCommit에서 실패하도록 구성한다.
        injectCompletionFailure(false);
        // When. TX1이 콜백 예외로 종료되면 오케스트레이터가 결과 확인 경로를 실행한다.
        var result = service.requestCheckIn(customer);
        // Then. 보류 응답과 독립 DB 연결에서의 마스터·이력 부재를 함께 확인한다.
        assertThat(result.outcome()).isEqualTo(OUTCOME_PENDING);
        assertThat(result.tranUuid()).isNotNull();
        assertThat(result.payoutId()).isNull();
        assertNoPayout();
        assertNoTransfer();
        verify(payoutRandom, times(1)).nextLong(MAX_AMOUNT);
    }

    /**
     * <p><strong>목적</strong> 실제 DB COMMIT 뒤 애플리케이션 콜백 오류가 발생해도 같은 지급으로 복구하는지 검증한다.</p>
     * <p><strong>검증 배경</strong> 호출이 예외로 끝나는 것과 DB 커밋 여부는 다르므로 거래를 다시 만들면 안 된다.</p>
     * <p><strong>사전 조건</strong> 최초 이력 flush 후 Spring afterCommit 콜백으로 예외를 주입한다.</p>
     * <p><strong>기대 결과</strong> 독립 조회에서 기존 UUID의 1원 PROCESSING 마스터·최초 이력 각 한 건을 확인하고 결과는
     * EXISTING이다. 추첨 1회, 이체 0건이다.</p>
     * <p><strong>정합성 위험</strong> 커밋된 지급을 실패로 보거나 새 금액을 추첨할 수 있다. 네트워크 응답 유실과는 별도의 콜백 시나리오다.</p>
     */
    @Test
    void exceptionAfterActualCommitReturnsExistingWithoutReinsert() {
        // Given. Spring afterCommit 콜백 예외를 구성한다.
        injectCompletionFailure(true);
        // When. 실제 커밋 뒤 콜백 예외가 전파되면 별도 읽기 경계에서 기존 지급을 확인한다.
        var result = service.requestCheckIn(customer);
        // Then. 기존 선점 응답과 커밋된 마스터·최초 이력, 추가 추첨 부재를 검증한다.
        assertThat(result.outcome()).isEqualTo(EXISTING);
        assertCommittedClaim(result, "2026-11-24", 1);
        assertNoTransfer();
        verify(payoutRandom, times(1)).nextLong(MAX_AMOUNT);
    }

    /**
     * <p><strong>목적</strong> 커밋 오류 후 최초 이력 검증 조회까지 실패하면 보류하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 이력 검증 근거가 불충분한 상태에서 성공·실패를 확정하면 실제 지급 상태와 어긋날 수 있다.</p>
     * <p><strong>사전 조건</strong> DB COMMIT 뒤 afterCommit 예외를 주입하고, 후속 이력 조회 Spy도 예외를 반환하도록 구성한다.</p>
     * <p><strong>기대 결과</strong> OUTCOME_PENDING과 비어 있는 지급 ID·금액을 확인한다. 독립 조회에는 후보 UUID의 최초 이력이 한
     * 건이며 추첨 1회와 이체 0건을 확인한다.</p>
     * <p><strong>정합성 위험</strong> 조회 오류를 미지급 확정으로 오해해 이미 선점된 지급을 다시 실행할 수 있다.</p>
     */
    @Test
    void failedVerificationOfAnUncertainCommitReturnsPending() {
        // Given. 실제 커밋 이후 콜백과 별도 읽기의 이력 조회가 실패하도록 제어한다.
        injectCompletionFailure(true);
        doThrow(new DataAccessResourceFailureException("injected verification failure"))
                .when(histories).findByTranUuidAndTranSeq(any(UUID.class), eq(1));
        // When. 커밋 결과 확인 시 Spy 예외가 나도록 구성한 선점 요청을 실행한다.
        var result = service.requestCheckIn(customer);
        // Then. 보류 응답과 독립 연결에서 확인되는 최초 이력은 동시에 성립할 수 있다.
        assertThat(result.outcome()).isEqualTo(OUTCOME_PENDING);
        assertThat(result.payoutId()).isNull();
        assertThat(result.payoutAmount()).isNull();
        assertThat(observer.queryForObject("""
                SELECT COUNT(*) FROM events_payouts_history WHERE tran_uuid = UNHEX(?) AND tran_seq = 1
                """, Integer.class, uuidHex(result.tranUuid()))).isOne();
        verify(payoutRandom, times(1)).nextLong(MAX_AMOUNT);
        assertNoTransfer();
    }

    private void injectCompletionFailure(boolean afterCommit) {
        doAnswer(invocation -> {
            var written = persistHistory(invocation.getArgument(0));
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    if (!afterCommit) {
                        throw new DataAccessResourceFailureException("injected before commit");
                    }
                }

                @Override
                public void afterCommit() {
                    if (afterCommit) {
                        throw new DataAccessResourceFailureException("injected after commit");
                    }
                }
            });
            return written;
        }).when(histories).saveAndFlush(any(EventPayoutHistory.class));
    }

    private EventPayoutHistory persistHistory(EventPayoutHistory history) {
        entityManager.persist(history);
        entityManager.flush();
        return history;
    }

    private void receiveAt(String instant) {
        when(payoutClock.instant()).thenReturn(Clock.fixed(Instant.parse(instant), ZoneOffset.UTC).instant());
    }

    private void assertRejectedWithoutWrites() {
        assertThatThrownBy(() -> service.requestCheckIn(customer)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(payoutRandom);
        assertNoPayout();
    }

    private void assertClaim(PayoutClaimResult result, String date, long amount) {
        assertThat(result.outcome()).isEqualTo(CLAIMED);
        assertCommittedClaim(result, date, amount);
    }

    private void assertCommittedClaim(PayoutClaimResult result, String date, long amount) {
        assertThat(result.tranDate()).isEqualTo(LocalDate.parse(date));
        assertThat(result.payoutAmount()).isEqualTo(amount);
        assertThat(result.payoutStatus()).isEqualTo("PROCESSING");
        assertThat(observer.queryForList("""
                SELECT payout_period_key, HEX(tran_uuid) AS uuid, CAST(tran_date AS CHAR) AS business_date,
                       payout_amount, payout_status
                FROM events_payouts WHERE customer_no = ? AND event_product_id = ?
                """, customer, productId)).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("payout_period_key", date).containsEntry("business_date", date)
                .containsEntry("payout_amount", amount).containsEntry("payout_status", "PROCESSING")
                .containsEntry("uuid", uuidHex(result.tranUuid())));
        assertThat(observer.queryForList("""
                SELECT attempt_no, tran_seq, tran_status, HEX(tran_uuid) AS uuid,
                       CAST(tran_date AS CHAR) AS business_date, payout_id
                FROM events_payouts_history WHERE customer_no = ? AND event_product_id = ?
                """, customer, productId)).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("attempt_no", 1L).containsEntry("tran_seq", 1L)
                .containsEntry("tran_status", "PROCESSING").containsEntry("business_date", date)
                .containsEntry("payout_id", result.payoutId()).containsEntry("uuid", uuidHex(result.tranUuid())));
    }

    private static String uuidHex(UUID uuid) {
        return uuid.toString().replace("-", "").toUpperCase(java.util.Locale.ROOT);
    }

    private void assertNoPayout() {
        for (String table : new String[] {"events_payouts", "events_payouts_history"}) {
            assertThat(observer.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE customer_no = ?",
                    Integer.class, customer)).isZero();
        }
    }

    private void assertNoTransfer() {
        assertThat(observer.queryForObject("SELECT COUNT(*) FROM account_entries WHERE customer_no IN (?, ?)",
                Integer.class, customer, funder)).isZero();
        assertThat(observer.queryForObject("SELECT balance FROM accounts WHERE account_no = ?", Long.class, debit))
                .isEqualTo(10000);
        assertThat(observer.queryForList("SELECT balance FROM accounts WHERE customer_no = ?", Long.class, customer))
                .containsExactlyInAnyOrder(500L, 500L, 500L);
    }

    private void insertCustomer(String customerNo) {
        jdbc.update("""
                INSERT INTO customers (customer_no, join_date, status, created_datetime, updated_datetime)
                VALUES (?, '2026-10-01', 'ACTIVE', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, customerNo);
    }

    private void insertAccount(String accountNo, String customerNo, String status, long balance) {
        jdbc.update("""
                INSERT INTO accounts (
                    account_no, customer_no, account_open_date, account_type, status, balance,
                    created_datetime, updated_datetime
                ) VALUES (?, ?, '2026-10-01', 'DEPOSIT', ?, ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, accountNo, customerNo, status, balance);
    }
}
