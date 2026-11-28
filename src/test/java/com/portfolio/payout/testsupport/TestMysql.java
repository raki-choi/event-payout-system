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

    private final String token;
    private final String appPassword;
    private final String observerPassword;
    private final String serverUuid;

    TestMysql(Environment environment) throws SQLException {
        token = requiredHex(environment, "PAYOUT_TEST_INSTANCE_TOKEN");
        appPassword = requiredHex(environment, "PAYOUT_TEST_APP_PASSWORD");
        observerPassword = requiredHex(environment, "PAYOUT_TEST_OBSERVER_PASSWORD");
        if (appPassword.equals(observerPassword)) {
            throw new IllegalStateException("테스트 앱과 관측 계정의 비밀번호를 분리해야 합니다.");
        }
        try (var direct = DriverManager.getConnection(jdbcUrl(PORT, false), APP, appPassword)) {
            serverUuid = verify(direct, false);
        }
        try (var observer = DriverManager.getConnection(jdbcUrl(PORT, true), OBSERVER, observerPassword)) {
            verify(observer, true);
        }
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
                                """, Long.class, SCHEMA, table, index) > 0);
    }

    DataSource source(int port, boolean observer) {
        return new DriverManagerDataSource(jdbcUrl(port, observer),
                observer ? OBSERVER : APP, observer ? observerPassword : appPassword) {
            @Override
            protected Connection getConnectionFromDriver(Properties properties) throws SQLException {
                // Connector/J에서 연결 초기화 SQL 및 자동 재연결 옵션을 외부 설정으로 받지 않는다.
                Connection connection = super.getConnectionFromDriver(properties);
                try {
                    verify(connection, observer);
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

    private static String jdbcUrl(int port, boolean observer) {
        return "jdbc:mysql://" + HOST + ":" + port + "/" + (observer ? GUARD_SCHEMA : SCHEMA)
                + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"
                + "&sslMode=DISABLED&allowPublicKeyRetrieval=true&useCompression=false&useServerPrepStmts=false"
                + "&connectTimeout=5000&socketTimeout=180000";
    }

    private String verify(Connection connection, boolean observer) throws SQLException {
        var login = (observer ? OBSERVER : APP) + "@%";
        String actualUuid;
        try (var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT DATABASE(), CURRENT_USER(), CURRENT_ROLE(), "
                     + "@@GLOBAL.server_uuid, @@GLOBAL.mandatory_roles, @@GLOBAL.partial_revokes")) {
            if (!result.next() || !(observer ? GUARD_SCHEMA : SCHEMA).equals(result.getString(1))
                    || !login.equals(result.getString(2)) || !"NONE".equals(result.getString(3))
                    || !result.getString(5).isEmpty() || !result.getBoolean(6)) {
                throw invalidTarget("스키마 또는 테스트 계정/role 불일치");
            }
            actualUuid = result.getString(4);
            if (actualUuid == null || (serverUuid != null && !serverUuid.equals(actualUuid))) {
                throw invalidTarget("직접 연결과 JDBC 대상의 서버 UUID 불일치");
            }
        }
        try (var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT token FROM " + GUARD_SCHEMA + ".instance_identity")) {
            if (!result.next() || !token.equals(result.getString(1)) || result.next()) {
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
        if (!grants.equals(expectedGrants(observer))) {
            throw invalidTarget("테스트 계정 권한 불일치");
        }
        return actualUuid;
    }

    private static Set<String> expectedGrants(boolean observer) {
        String to = " TO `" + (observer ? OBSERVER : APP) + "`@`%`";
        Set<String> grants = new HashSet<>();
        grants.add("GRANT USAGE ON *.*" + to);
        grants.add("GRANT SELECT ON `" + GUARD_SCHEMA + "`.`instance_identity`" + to);
        if (observer) {
            for (String table : OBSERVED_TABLES) {
                grants.add("GRANT SELECT ON `performance_schema`.`" + table + "`" + to);
            }
        } else {
            grants.add("GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, REFERENCES, INDEX, ALTER ON `"
                    + SCHEMA + "`.*" + to);
        }
        return grants;
    }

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
