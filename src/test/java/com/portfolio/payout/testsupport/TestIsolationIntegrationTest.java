package com.portfolio.payout.testsupport;

import com.portfolio.payout.EventPayoutSystemApplication;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataAccessException;
import org.springframework.test.context.TestPropertySource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** MySQL 테스트 연결 차단과 커밋된 fixture의 격리를 실제 DB에서 검증한다. */
@IsolatedMysqlTest
@SpringBootTest
@TestPropertySource(properties = "payout.test.evidence-group=safety")
class TestIsolationIntegrationTest {

    @Autowired TestMysql mysql;

    /**
     * 정상 인스턴스에 접속할 수 있어도 별도 개발 URL이나 Flyway URL이 주어지면
     * Spring의 DataSource가 생성되기 전에 실패해야 한다. 우회가 가능하면 초기화가 타 DB에 쓰일 수 있다.
     */
    @Test
    void rejectsDevelopmentAndAlternateFlywayTargetsBeforePoolCreation() {
        var wrongUrl = "jdbc:mysql://127.0.0.1:3307/event_payout";
        context().withPropertyValues("spring.datasource.url=" + wrongUrl).run(context ->
                assertThat(context.getStartupFailure()).hasRootCauseMessage(
                        "테스트 DataSource에는 테스트 전용 기본 URL 및 계정만 허용됩니다."));
        context().withPropertyValues("spring.flyway.url=" + wrongUrl).run(context ->
                assertThat(context.getStartupFailure()).hasRootCauseMessage(
                        "테스트의 별도 Flyway 연결·초기화 설정은 허용되지 않습니다. spring.flyway.url"));
    }

    /**
     * 전용 설정이 비어 있으면 개발 정보가 함께 있어도 fallback 없이 종료해야 한다.
     * 빈 환경으로부터 DB 연결을 만들면 개발 데이터를 시험 fixture가 변경할 수 있다.
     */
    @Test
    void missingTestCredentialsDoNotFallBackToDevelopmentCredentials() {
        var environment = new MockEnvironment().withProperty("DB_USERNAME", "payout_app")
                .withProperty("DB_PASSWORD", "unused");
        assertThatThrownBy(() -> new TestMysql(environment)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PAYOUT_TEST_INSTANCE_TOKEN");
    }

    /**
     * 포트, 스키마와 앱 계정이 동일한 실제 서버에서도 다른 설치 표식이면 차단해야 한다.
     * 포트 재지정 또는 잘못 실행한 인스턴스에 Flyway를 실행할 위험을 검증한다.
     */
    @Test
    void rejectsConnectionWhenInstanceIdentityDoesNotMatch() {
        var actualToken = System.getenv("PAYOUT_TEST_INSTANCE_TOKEN");
        var wrongToken = (actualToken.charAt(0) == '0' ? "1" : "0") + actualToken.substring(1);
        var environment = new MockEnvironment().withProperty("PAYOUT_TEST_INSTANCE_TOKEN", wrongToken)
                .withProperty("PAYOUT_TEST_APP_PASSWORD", System.getenv("PAYOUT_TEST_APP_PASSWORD"))
                .withProperty("PAYOUT_TEST_OBSERVER_PASSWORD", System.getenv("PAYOUT_TEST_OBSERVER_PASSWORD"));

        assertThatThrownBy(() -> new TestMysql(environment))
                .hasMessageContaining("Compose 초기화 표식 불일치");
    }

    /**
     * 관측용 계정만 NOWAIT 증거를 조회하고 앱 계정은 설치 표식을 쓸 수 없어야 한다.
     * 같은 DB에서 별도 직접 연결로 테이블별 권한의 실효성을 확인한다.
     */
    @Test
    void observationAndWritePrivilegesAreSeparated() {
        var app = mysql.directJdbc();
        var observer = mysql.performanceJdbc();
        assertThat(observer.queryForObject("SELECT COUNT(*) FROM performance_schema.threads", Long.class))
                .isPositive();
        assertThatThrownBy(() -> app.queryForObject("SELECT COUNT(*) FROM performance_schema.threads", Long.class))
                .rootCause().isInstanceOfSatisfying(SQLException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(1142));
        assertThatThrownBy(() -> observer.queryForObject("SELECT COUNT(*) FROM " + mysql.schema() + ".accounts", Long.class))
                .rootCause().isInstanceOfSatisfying(SQLException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(1142));
        assertThatThrownBy(() -> app.update("UPDATE " + mysql.guardSchema() + ".instance_identity SET token = token"))
                .rootCause().isInstanceOfSatisfying(SQLException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(1142));
    }

    /**
     * 고객과 계좌를 INSERT한 뒤 setup의 중간 PK 오류를 발생시킨다.
     * 실제 새 행은 롤백되고 같은 DB의 다른 fixture는 그대로 유지돼야 한다.
     */
    @Test
    void partialSetupRollbackDoesNotDeleteOtherFixture() {
        var jdbc = mysql.directJdbc();
        var existing = key();
        var attempted = key();
        var retained = new CommittedFixtures(jdbc);
        var incomplete = new CommittedFixtures(jdbc);
        createCustomerAndAccount(jdbc, retained, existing, 600);
        assertThatThrownBy(() -> incomplete.create(() -> {
            insertCustomerAndAccount(jdbc, attempted, 100);
            insertCustomer(jdbc, existing);
        })).isInstanceOf(DuplicateKeyException.class);
        assertThat(accountCount(jdbc, attempted)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customers WHERE customer_no = ?",
                Long.class, attempted)).isZero();
        assertThat(balance(jdbc, existing)).isEqualTo(600);
    }

    /**
     * 별도 test 컨텍스트로 probea의 Flyway 적용을 마친 뒤 같은 키의 확정 행을 두 스키마에 만든다.
     * 준비 트랜잭션의 COMMIT 이후에만 상대 작업의 준비를 알리고, 준비 실패는 최초 예외로 전달한다.
     * 본문 장애 이후에도 safety 100원과 probea 500원 및 스키마별 접근 제한이 보존돼야 한다.
     */
    @Test
    void failingTestPreservesCommittedRowsWhilePeerIsRunning() throws Exception {
        var jdbc = mysql.directJdbc();
        // Given: 다른 시험의 선행 실행 없이 검증된 접속 경로에서 V1~V9를 적용한다.
        try (var peerContext = new SpringApplicationBuilder(EventPayoutSystemApplication.class,
                TestMysqlConfiguration.class).profiles("test").web(WebApplicationType.NONE)
                .properties("spring.main.banner-mode=off").run("--payout.test.evidence-group=probea")) {
            var peerMysql = peerContext.getBean(TestMysql.class);
            var peerJdbc = peerMysql.directJdbc();
            assertThat(peerJdbc.queryForList(
                    "SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank", String.class))
                    .containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9");
            assertThatThrownBy(() -> {
                try (var unexpected = java.sql.DriverManager.getConnection(
                        "jdbc:mysql://" + TestMysql.HOST + ":" + TestMysql.PORT + "/" + mysql.schema(),
                        "payout_ev_" + System.getenv("PAYOUT_TEST_EVIDENCE_RUN_ID") + "_safety",
                        System.getenv("PAYOUT_TEST_EVIDENCE_PASSWORD_PROBEA"))) {
                    assertThat(unexpected.isClosed()).isFalse();
                }
            }).isInstanceOfSatisfying(SQLException.class,
                    failure -> assertThat(failure.getErrorCode()).isEqualTo(1045));
            assertThat(peerMysql.schema()).isNotEqualTo(mysql.schema());
            var sharedKey = key();
            var ready = new CompletableFuture<Void>();
            var finished = new CountDownLatch(1);
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var peer = executor.submit(() -> {
                    try {
                        createCustomerAndAccount(peerJdbc, new CommittedFixtures(peerJdbc), sharedKey, 500);
                        // create가 반환되면 독립 트랜잭션의 COMMIT이 끝난 상태다.
                        ready.complete(null);
                        assertThat(finished.await(10, TimeUnit.SECONDS)).isTrue();
                        assertThat(balance(peerJdbc, sharedKey)).isEqualTo(500);
                        return null;
                    } catch (Exception | Error failure) {
                        ready.completeExceptionally(failure);
                        throw failure;
                    }
                });
                try {
                    try {
                        // When: 준비 실패를 시간 초과로 바꾸지 않고 원인 예외와 함께 받는다.
                        ready.get(10, TimeUnit.SECONDS);
                        assertThat(accountCount(jdbc, sharedKey)).isZero();
                        assertThatThrownBy(() -> {
                            createCustomerAndAccount(jdbc, new CommittedFixtures(jdbc), sharedKey, 100);
                            throw new IllegalStateException("본문 장애");
                        }).hasMessage("본문 장애");
                        assertThat(balance(jdbc, sharedKey)).isEqualTo(100);
                        assertThatThrownBy(() -> jdbc.queryForObject(
                                "SELECT COUNT(*) FROM " + peerMysql.schema() + ".accounts", Long.class))
                                .isInstanceOf(DataAccessException.class);
                    } finally {
                        finished.countDown();
                    }
                    peer.get(10, TimeUnit.SECONDS);
                } catch (Exception | Error failure) {
                    // 취소 후 executor 종료가 상대 작업을 기다린 다음 컨텍스트를 닫는다.
                    peer.cancel(true);
                    throw failure;
                }
            }
            // Then: 의도적인 본문 장애 뒤에도 두 독립 COMMIT의 결과를 확인한다.
            assertThat(balance(jdbc, sharedKey)).isEqualTo(100);
            assertThat(balance(peerJdbc, sharedKey)).isEqualTo(500);
        }
    }

    private static ApplicationContextRunner context() {
        return new ApplicationContextRunner().withUserConfiguration(TestMysqlConfiguration.class)
                .withPropertyValues("spring.datasource.url=" + TestMysql.BASE_URL,
                        "spring.datasource.username=payout_test_app", "spring.sql.init.mode=never");
    }

    private static void createCustomerAndAccount(JdbcTemplate jdbc, CommittedFixtures fixture, String key,
                                                 long initialBalance) {
        fixture.create(() -> insertCustomerAndAccount(jdbc, key, initialBalance));
    }

    private static void insertCustomerAndAccount(JdbcTemplate jdbc, String key, long initialBalance) {
        insertCustomer(jdbc, key);
        insertAccount(jdbc, key, key, initialBalance);
    }

    private static void insertAccount(JdbcTemplate jdbc, String account, String customer, long initialBalance) {
        jdbc.update("""
                INSERT INTO accounts (account_no, customer_no, account_open_date, account_type, status,
                    balance, created_datetime, updated_datetime)
                VALUES (?, ?, CURRENT_DATE(), 'DEPOSIT', 'ACTIVE', ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, account, customer, initialBalance);
    }

    private static void insertCustomer(JdbcTemplate jdbc, String key) {
        jdbc.update("""
                INSERT INTO customers (customer_no, join_date, status, created_datetime, updated_datetime)
                VALUES (?, CURRENT_DATE(), 'ACTIVE', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, key);
    }

    private static String key() {
        return "ISO" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private static long accountCount(JdbcTemplate jdbc, String key) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM accounts WHERE account_no = ?", Long.class, key);
    }

    private static long balance(JdbcTemplate jdbc, String key) {
        return jdbc.queryForObject("SELECT balance FROM accounts WHERE account_no = ?", Long.class, key);
    }
}
