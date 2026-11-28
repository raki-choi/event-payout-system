package com.portfolio.payout.testsupport;

import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** MySQL 테스트 연결 차단과 커밋된 fixture의 정리 범위를 실제 DB에서 검증한다. */
@IsolatedMysqlTest
@SpringBootTest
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
        assertThatThrownBy(() -> observer.queryForObject("SELECT COUNT(*) FROM event_payout_test.accounts", Long.class))
                .rootCause().isInstanceOfSatisfying(SQLException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(1142));
        assertThatThrownBy(() -> app.update("UPDATE event_payout_test_guard.instance_identity SET token = token"))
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
        try {
            assertThatThrownBy(() -> incomplete.create(() -> {
                insertCustomerAndAccount(jdbc, incomplete, attempted, 100);
                insertCustomer(jdbc, existing);
                return new CommittedFixtures.Owner(attempted);
            })).isInstanceOf(DuplicateKeyException.class);
            incomplete.clean();
            assertThat(accountCount(jdbc, attempted)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customers WHERE customer_no = ?",
                    Long.class, attempted)).isZero();
            assertThat(balance(jdbc, existing)).isEqualTo(600);
        } finally {
            retained.clean();
        }
    }

    /**
     * 별도 스레드에서 커밋된 대조군이 있는 상태로 다른 시험 본문이 실패한다.
     * 정리 후 실패 fixture의 고객·계좌만 없어져야 하며, 다른 시험의 잔액이 그대로 유지돼야 한다.
     */
    @Test
    void failingTestCleansOnlyItsOwnCommittedRowsWhilePeerIsRunning() throws Exception {
        var jdbc = mysql.directJdbc();
        var peerKey = key();
        var failedKey = key();
        var ready = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var peer = executor.submit(() -> {
                var fixture = new CommittedFixtures(jdbc);
                createCustomerAndAccount(jdbc, fixture, peerKey, 500);
                try {
                    ready.countDown();
                    assertThat(finished.await(10, TimeUnit.SECONDS)).isTrue();
                    assertThat(balance(jdbc, peerKey)).isEqualTo(500);
                    return true;
                } finally {
                    fixture.clean();
                }
            });
            try {
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> {
                    var fixture = new CommittedFixtures(jdbc);
                    createCustomerAndAccount(jdbc, fixture, failedKey, 100);
                    try {
                        throw new IllegalStateException("본문 장애");
                    } finally {
                        fixture.clean();
                    }
                }).hasMessage("본문 장애");
                assertThat(accountCount(jdbc, failedKey)).isZero();
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customers WHERE customer_no = ?",
                        Long.class, failedKey)).isZero();
            } finally {
                finished.countDown();
            }
            assertThat(peer.get(10, TimeUnit.SECONDS)).isTrue();
            assertThat(accountCount(jdbc, peerKey)).isZero();
        }
    }

    /**
     * 정리할 고객에 이 fixture가 등록하지 않은 계좌가 연결된 상황을 검증한다.
     * 고객 삭제가 실패하면 앞서 정리한 소유 계좌도 롤백되며 외부 계좌는 그대로 남아야 한다.
     */
    @Test
    void cleanupRollsBackWhenAnOutsideRowReferencesAnOwnedCustomer() {
        var jdbc = mysql.directJdbc();
        var customer = key();
        var outside = key();
        var fixture = new CommittedFixtures(jdbc);
        createCustomerAndAccount(jdbc, fixture, customer, 600);
        try {
            insertAccount(jdbc, outside, customer, 700);
            assertThatThrownBy(fixture::clean).isInstanceOf(DataIntegrityViolationException.class);
            assertThat(balance(jdbc, customer)).isEqualTo(600);
            assertThat(balance(jdbc, outside)).isEqualTo(700);
        } finally {
            jdbc.update("DELETE FROM accounts WHERE account_no = ? AND customer_no = ?", outside, customer);
            fixture.clean();
        }
        assertThat(accountCount(jdbc, customer)).isZero();
    }

    private static ApplicationContextRunner context() {
        return new ApplicationContextRunner().withUserConfiguration(TestMysqlConfiguration.class)
                .withPropertyValues("spring.datasource.url=" + TestMysql.BASE_URL,
                        "spring.datasource.username=payout_test_app", "spring.sql.init.mode=never");
    }

    private static void createCustomerAndAccount(JdbcTemplate jdbc, CommittedFixtures fixture, String key,
                                                 long initialBalance) {
        fixture.create(() -> {
            insertCustomerAndAccount(jdbc, fixture, key, initialBalance);
            return new CommittedFixtures.Owner(key);
        });
    }

    private static void insertCustomerAndAccount(JdbcTemplate jdbc, CommittedFixtures fixture, String key,
                                                 long initialBalance) {
        insertCustomer(jdbc, key);
        insertAccount(jdbc, key, key, initialBalance);
        fixture.accountInserted(key);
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
