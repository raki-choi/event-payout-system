package com.portfolio.payout.testsupport;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

import javax.sql.DataSource;

import org.awaitility.Awaitility;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** 공유 개발 DB 설정과 무관하게 승인된 Compose 인스턴스에만 연결한다. */
public final class TestMysql {

    public static final String HOST = "127.0.0.1";
    public static final int PORT = 3308;
    public static final String SCHEMA = "event_payout_test";
    static final String BASE_URL = "jdbc:mysql://" + HOST + ":" + PORT + "/" + SCHEMA;

    private static final String GUARD_SCHEMA = "event_payout_test_guard";
    private static final String APP = "payout_test_app";
    private static final String OBSERVER = "payout_test_observer";
    private static final List<String> OBSERVED_TABLES = List.of("data_lock_waits", "data_locks", "threads",
            "events_statements_history", "events_errors_summary_global_by_error");

    private static final Set<String> EVIDENCE_GROUPS = Set.of("ordinary", "transfer", "tx1", "tx2", "tx3", "tx4", "safety", "probea", "probeb");

    private final Target bootstrap;
    private final Target application;
    private final Target observer;
    private final String serverUuid;

    TestMysql(Environment environment) throws SQLException {
        String token = requiredHex(environment, "PAYOUT_TEST_INSTANCE_TOKEN");
        String appPassword = requiredHex(environment, "PAYOUT_TEST_APP_PASSWORD");
        String observerPassword = requiredHex(environment, "PAYOUT_TEST_OBSERVER_PASSWORD");
        if (appPassword.equals(observerPassword)) {
            throw new IllegalStateException("테스트 앱과 관측 계정의 비밀번호를 분리해야 합니다.");
        }

        bootstrap = new Target(SCHEMA, APP, appPassword, GUARD_SCHEMA, token, false);
        observer = new Target(GUARD_SCHEMA, OBSERVER, observerPassword, GUARD_SCHEMA, token, true);
        try (var direct = DriverManager.getConnection(jdbcUrl(PORT, bootstrap.schema()), APP, appPassword)) {
            serverUuid = verify(direct, bootstrap, null);
        }
        String expectedUuid = environment.getRequiredProperty("PAYOUT_TEST_EVIDENCE_SERVER_UUID");
        if (!serverUuid.equals(expectedUuid)) {
            throw invalidTarget("증거 보존 실행의 서버 UUID 불일치");
        }
        String group = environment.getProperty("payout.test.evidence-group", "ordinary");
        application = evidenceTarget(environment, group, appPassword, observerPassword);
        try (var verified = source(PORT, false).getConnection()) {
            // Flyway 및 풀 초기화 전에 실행 스키마와 최소 권한을 검증한다.
        }
        try (var verified = source(PORT, true).getConnection()) {
            // 관측 연결은 기존 테스트 전용 서버와 관측 권한을 사용한다.
        }
    }

    private static Target evidenceTarget(Environment environment, String group,
                                         String appPassword, String observerPassword) {
        if (!EVIDENCE_GROUPS.contains(group)) {
            throw new IllegalStateException("허용되지 않은 증거 보존 시험 그룹");
        }
        String run = environment.getProperty("PAYOUT_TEST_EVIDENCE_RUN_ID");
        if (run == null || !run.matches("[a-f0-9]{12}")) {
            throw new IllegalStateException("증거 보존 시험에는 신규 검수 실행 ID가 필요합니다.");
        }
        String password = requiredHex(environment, "PAYOUT_TEST_EVIDENCE_PASSWORD_" + group.toUpperCase(java.util.Locale.ROOT));
        if (password.equals(appPassword) || password.equals(observerPassword)) {
            throw new IllegalStateException("증거 보존 계정에는 별도의 테스트 자격을 사용해야 합니다.");
        }
        String token = requiredHex(environment, "PAYOUT_TEST_EVIDENCE_TOKEN");
        return new Target("payout_evidence_" + run + "_" + group, "payout_ev_" + run + "_" + group,
                password, "payout_ev_guard_" + run, token, false);
    }

    public String schema() {
        return application.schema();
    }

    String guardSchema() {
        return application.guardSchema();
    }

    public JdbcTemplate directJdbc() {
        return new JdbcTemplate(source(PORT, false));
    }

    public JdbcTemplate performanceJdbc() {
        return new JdbcTemplate(source(PORT, true));
    }

    /** 대기하는 실제 InnoDB 인덱스 레코드를 별도 관측 연결에서 확인한다. */
    public void awaitLockWait(String table, String index) {
        var performance = performanceJdbc();
        Awaitility.await(table + "." + index + " InnoDB 잠금 대기")
                .pollInterval(Duration.ofMillis(25)).atMost(Duration.ofSeconds(5)).until(() ->
                        performance.queryForObject("""
                                SELECT COUNT(*)
                                FROM performance_schema.data_lock_waits waits
                                JOIN performance_schema.data_locks locks
                                    ON locks.ENGINE = waits.ENGINE
                                    AND locks.ENGINE_LOCK_ID = waits.REQUESTING_ENGINE_LOCK_ID
                                WHERE locks.OBJECT_SCHEMA = ? AND locks.OBJECT_NAME = ? AND locks.INDEX_NAME = ?
                                """, Long.class, schema(), table, index) > 0);
    }

    DataSource source(int port, boolean observe) {
        return source(port, observe ? observer : application);
    }

    /** The physical proxy comparison uses the matching bootstrap schema on both servers. */
    DataSource bootstrapSource(int port) {
        return source(port, bootstrap);
    }

    private DataSource source(int port, Target target) {
        return new DriverManagerDataSource(jdbcUrl(port, target.schema()), target.username(), target.password()) {
            @Override
            protected Connection getConnectionFromDriver(Properties properties) throws SQLException {
                // Connector/J에서 연결 초기화 SQL 및 자동 재연결 옵션을 외부 설정으로 받지 않는다.
                Connection connection = super.getConnectionFromDriver(properties);
                try {
                    verify(connection, target, serverUuid);
                    return connection;
                } catch (SQLException | RuntimeException failure) {
                    try {
                        connection.close();
                    } catch (SQLException closeFailure) {
                        failure.addSuppressed(closeFailure);
                    }
                    throw failure;
                }
            }
        };
    }

    static String jdbcUrl(int port, boolean observer) {
        return jdbcUrl(port, observer ? GUARD_SCHEMA : SCHEMA);
    }

    private static String jdbcUrl(int port, String schema) {
        return "jdbc:mysql://" + HOST + ":" + port + "/" + schema
                + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"
                + "&sslMode=DISABLED&allowPublicKeyRetrieval=true&useCompression=false&useServerPrepStmts=false"
                + "&connectTimeout=5000&socketTimeout=180000";
    }

    private static String verify(Connection connection, Target target, String expectedUuid) throws SQLException {
        String actualUuid;
        try (var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT DATABASE(), CURRENT_USER(), CURRENT_ROLE(), "
                     + "@@GLOBAL.server_uuid, @@GLOBAL.mandatory_roles, @@GLOBAL.partial_revokes")) {
            if (!result.next() || !target.schema().equals(result.getString(1))
                    || !(target.username() + "@%").equals(result.getString(2)) || !"NONE".equals(result.getString(3))
                    || !result.getString(5).isEmpty() || !result.getBoolean(6)) {
                throw invalidTarget("스키마 또는 테스트 계정/role 불일치");
            }
            actualUuid = result.getString(4);
            if (actualUuid == null || (expectedUuid != null && !expectedUuid.equals(actualUuid))) {
                throw invalidTarget("직접 연결과 JDBC 대상의 서버 UUID 불일치");
            }
        }
        try (var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT token FROM " + target.guardSchema() + ".instance_identity")) {
            if (!result.next() || !target.token().equals(result.getString(1)) || result.next()) {
                throw invalidTarget("Compose 초기화 표식 불일치");
            }
        }
        Set<String> grants = new HashSet<>();
        try (var statement = connection.createStatement();
             var result = statement.executeQuery("SHOW GRANTS FOR CURRENT_USER()")) {
            while (result.next()) {
                grants.add(result.getString(1));
            }
        }
        if (!grants.equals(expectedGrants(target))) {
            throw invalidTarget("테스트 계정 권한 불일치");
        }
        return actualUuid;
    }

    private static Set<String> expectedGrants(Target target) {
        String to = " TO `" + target.username() + "`@`%`";
        Set<String> grants = new HashSet<>();
        grants.add("GRANT USAGE ON *.*" + to);
        grants.add("GRANT SELECT ON `" + target.guardSchema() + "`.`instance_identity`" + to);
        if (target.observe()) {
            for (String table : OBSERVED_TABLES) {
                grants.add("GRANT SELECT ON `performance_schema`.`" + table + "`" + to);
            }
        } else {
            grants.add("GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, REFERENCES, INDEX, ALTER ON `"
                    + target.schema() + "`.*" + to);
        }
        return grants;
    }

    private record Target(String schema, String username, String password, String guardSchema, String token,
                          boolean observe) {}

    private static String requiredHex(Environment environment, String key) {
        String value = environment.getProperty(key);
        if (value == null || !value.matches("[a-f0-9]{64}")) {
            throw new IllegalStateException(key + "에 테스트 전용 64자리 소문자 16진수를 설정하세요.");
        }
        return value;
    }

    private static SQLException invalidTarget(String reason) {
        return new SQLException("격리 MySQL 검증 실패 — " + reason);
    }

    /** 검증된 테스트 인스턴스로만 전달하는 루프백 프록시의 포트. */
    public record ProxyPort(int port) {
    }
}
