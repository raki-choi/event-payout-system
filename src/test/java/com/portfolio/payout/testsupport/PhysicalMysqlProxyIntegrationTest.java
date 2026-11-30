package com.portfolio.payout.testsupport;

import com.portfolio.payout.event.service.MysqlCommitFaultProxy;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 동일 검수 자격의 별도 MySQL로 잘못 연결된 프록시에서 물리 인스턴스 검사를 확인한다. */
@Tag("physical-mysql-control")
@IsolatedMysqlTest
@SpringBootTest
class PhysicalMysqlProxyIntegrationTest {

    @Autowired TestMysql mysql;

    /**
     * 정상 및 대조 MySQL을 독립 연결로 확인한 다음 실제 TCP 프록시를 거친다.
     * 서버 UUID가 다른 경우 Flyway가 JDBC 연결을 얻지 못하고 양쪽 금융 데이터가 보존돼야 한다.
     */
    @Test
    void rejectsWrongPhysicalServerBeforeFlywayCanWrite() throws Exception {
        int controlPort = Integer.parseInt(System.getenv("PAYOUT_TEST_CONTROL_PORT"));
        assertThat(controlPort).isBetween(1024, 65535).isNotEqualTo(TestMysql.PORT);
        String url = TestMysql.jdbcUrl(controlPort, false);
        String password = System.getenv("PAYOUT_TEST_APP_PASSWORD");
        var normal = mysql.directJdbc();
        var control = new JdbcTemplate(new DriverManagerDataSource(url, "payout_test_app", password));
        var bootstrap = new JdbcTemplate(mysql.bootstrapSource(TestMysql.PORT));
        String acceptedUuid = serverIdentity(bootstrap);
        assertThat(normal.queryForObject("SELECT @@server_uuid", String.class)).isEqualTo(acceptedUuid);
        assertThat(normal.queryForObject("SELECT DATABASE()", String.class)).isEqualTo(mysql.schema())
                .isNotEqualTo(TestMysql.SCHEMA);
        assertThat(normal.queryForList("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank",
                String.class)).endsWith("9");
        String rejectedUuid = serverIdentity(control);
        assertThat(rejectedUuid).isNotEqualTo(acceptedUuid);
        assertThat(control.queryForList("SHOW GRANTS FOR CURRENT_USER()"))
                .isEqualTo(bootstrap.queryForList("SHOW GRANTS FOR CURRENT_USER()"));
        assertThat(control.queryForObject("SELECT token FROM event_payout_test_guard.instance_identity", String.class))
                .isEqualTo(bootstrap.queryForObject("SELECT token FROM event_payout_test_guard.instance_identity", String.class));
        assertThat(control.queryForObject("SELECT COUNT(*) FROM accounts", Integer.class)).isPositive();
        assertThat(control.queryForList("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank", String.class))
                .endsWith("7");
        var before = List.of(snapshot(normal), snapshot(control));

        try (var good = new MysqlCommitFaultProxy(TestMysql.HOST, TestMysql.PORT);
             var bad = new MysqlCommitFaultProxy(TestMysql.HOST, controlPort);
             var direct = DriverManager.getConnection(url, "payout_test_app", password)) {
            assertThat(direct.isValid(2)).isTrue();
            assertThat(serverIdentity(new JdbcTemplate(mysql.bootstrapSource(good.port())))).isEqualTo(acceptedUuid);
            var goodRun = new JdbcTemplate(mysql.source(good.port(), false));
            assertThat(goodRun.queryForObject("SELECT DATABASE()", String.class)).isEqualTo(mysql.schema());
            assertThat(goodRun.queryForObject("SELECT @@server_uuid", String.class)).isEqualTo(acceptedUuid);
            var wrong = mysql.bootstrapSource(bad.port());
            assertThatThrownBy(wrong::getConnection).isInstanceOf(SQLException.class)
                    .hasMessageContaining("직접 연결과 JDBC 대상의 서버 UUID 불일치");
            assertThatThrownBy(() -> Flyway.configure().dataSource(wrong).load().migrate())
                    .hasStackTraceContaining("직접 연결과 JDBC 대상의 서버 UUID 불일치");
        }

        assertThat(List.of(snapshot(normal), snapshot(control))).isEqualTo(before);
        System.out.println("PHYSICAL_PROXY_UUID accepted=" + acceptedUuid + " rejected=" + rejectedUuid
                + " wrongPort=" + controlPort + " tables, rows and Flyway history preserved");
    }

    private String serverIdentity(JdbcTemplate jdbc) {
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo(TestMysql.SCHEMA);
        assertThat(jdbc.queryForObject("SELECT CURRENT_USER()", String.class)).isEqualTo("payout_test_app@%");
        assertThat(jdbc.queryForObject("SELECT CURRENT_ROLE()", String.class)).isEqualTo("NONE");
        assertThat(jdbc.queryForObject("SELECT @@GLOBAL.version_with_update", String.class)).isEqualTo("8.4.13.1");
        return jdbc.queryForObject("SELECT @@GLOBAL.server_uuid", String.class);
    }

    private List<Object> snapshot(JdbcTemplate jdbc) {
        var tables = jdbc.queryForList("""
                SELECT table_name FROM information_schema.tables
                WHERE table_schema=DATABASE() ORDER BY table_name
                """, String.class);
        var snapshot = new ArrayList<Object>();
        snapshot.add(tables);
        for (String query : List.of(
                "SELECT * FROM flyway_schema_history ORDER BY installed_rank",
                "SELECT * FROM customers ORDER BY customer_no", "SELECT * FROM accounts ORDER BY account_no",
                "SELECT * FROM event_main ORDER BY event_id", "SELECT * FROM event_products ORDER BY event_product_id",
                "SELECT * FROM account_entries ORDER BY entry_id", "SELECT * FROM events_payouts ORDER BY payout_id",
                "SELECT * FROM events_payouts_history ORDER BY payout_history_id")) {
            snapshot.add(jdbc.query(query, (rs, index) -> {
                var row = new ArrayList<String>();
                for (int col = 1; col <= rs.getMetaData().getColumnCount(); col++) {
                    byte[] value = rs.getBytes(col);
                    row.add(value == null ? null : java.util.HexFormat.of().formatHex(value));
                }
                return row;
            }));
        }
        return snapshot;
    }
}
