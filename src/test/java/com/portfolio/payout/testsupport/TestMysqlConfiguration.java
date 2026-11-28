package com.portfolio.payout.testsupport;

import java.sql.SQLException;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

@TestConfiguration(proxyBeanMethods = false)
class TestMysqlConfiguration {

    @Bean
    TestMysql testMysql(Environment environment) throws SQLException {
        if (!TestMysql.BASE_URL.equals(environment.getProperty("spring.datasource.url"))
                || !"payout_test_app".equals(environment.getProperty("spring.datasource.username"))) {
            throw new IllegalStateException("테스트 DataSource에는 테스트 전용 기본 URL 및 계정만 허용됩니다.");
        }
        var properties = Binder.get(environment);
        for (var key : new String[] {"spring.flyway.url", "spring.flyway.user", "spring.flyway.password"}) {
            if (environment.containsProperty(key) || properties.bind(key, String.class).isBound()) {
                throw new IllegalStateException("테스트의 별도 Flyway 연결·초기화 설정은 허용되지 않습니다. " + key);
            }
        }
        if (properties.bind("spring.flyway.jdbc-properties", Bindable.mapOf(String.class, String.class)).isBound()
                || properties.bind("spring.flyway.init-sqls", Bindable.listOf(String.class)).isBound()) {
            throw new IllegalStateException("테스트의 Flyway JDBC 옵션과 초기화 SQL은 허용되지 않습니다.");
        }
        if (!environment.getProperty("spring.flyway.clean-disabled", Boolean.class, true)) {
            throw new IllegalStateException("테스트에서 Flyway clean을 활성화할 수 없습니다.");
        }
        if (!"never".equals(environment.getProperty("spring.sql.init.mode"))) {
            throw new IllegalStateException("테스트 환경의 SQL 초기화 모드는 never여야 합니다.");
        }
        return new TestMysql(environment);
    }

    @Bean
    HikariDataSource dataSource(TestMysql mysql, ObjectProvider<TestMysql.ProxyPort> proxy,
                                Environment environment) {
        var proxyPort = proxy.getIfAvailable();
        var dataSource = new HikariDataSource();
        dataSource.setDataSource(mysql.source(proxyPort == null ? TestMysql.PORT : proxyPort.port(), false));
        dataSource.setMaximumPoolSize(environment.getRequiredProperty("spring.datasource.hikari.maximum-pool-size",
                Integer.class));
        dataSource.setMinimumIdle(environment.getRequiredProperty("spring.datasource.hikari.minimum-idle",
                Integer.class));
        dataSource.setConnectionTimeout(environment.getRequiredProperty("spring.datasource.hikari.connection-timeout",
                Long.class));
        dataSource.addDataSourceProperty("socketTimeout", "180000");
        if (proxyPort != null) {
            dataSource.setConnectionInitSql("SET SESSION innodb_lock_wait_timeout = 3");
        }
        return dataSource;
    }
}
