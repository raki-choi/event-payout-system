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

    public LocalDatabaseVerifier(DataSource dataSource) {
        this.dataSource = dataSource;
    }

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