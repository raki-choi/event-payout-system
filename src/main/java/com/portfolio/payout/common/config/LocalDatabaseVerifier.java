package com.portfolio.payout.common.config;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;

import javax.sql.DataSource;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("local")
public class LocalDatabaseVerifier implements ApplicationRunner {

    private final DataSource dataSource;

    /** 로컬 시작 점검에 애플리케이션이 사용하는 데이터 소스를 연결한다. */
    public LocalDatabaseVerifier(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** 로컬 프로필 시작 시 실제 접속한 DB 이름과 MySQL 버전을 확인한다. */
    @Override
    public void run(ApplicationArguments args) throws Exception {

        String sql = "SELECT DATABASE(), VERSION()";

        try (Connection conn = dataSource.getConnection();
             PreparedStatement pstmt = conn.prepareStatement(sql);
             ResultSet rs = pstmt.executeQuery()) {

            if (rs.next()) {
                System.out.println(
                        "[DB CONNECTED] Database = " + rs.getString(1)
                );

                System.out.println(
                        "[DB CONNECTED] MySQL = " + rs.getString(2)
                );
            }
        }
    }
}