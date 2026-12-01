package db.migration;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.springframework.core.io.ClassPathResource;

/** 기존 수신 이체의 입출금 쌍을 확인한 다음 UUID 인덱스를 교체한다. */
public class V9__enforce_account_entry_uuid_type_uniqueness extends BaseJavaMigration {

    /** MySQL의 ALTER TABLE은 암시적으로 커밋하므로 Flyway 트랜잭션 밖에서 실행한다. */
    @Override
    public boolean canExecuteInTransaction() {
        return false;
    }

    /**
     * 기존 원장에 입출금 쌍 이상이 있으면 인덱스 변경 전에 중단한다.
     * 검증을 통과하면 같은 UUID에서 동일 거래 유형이 중복되지 않도록 제약을 교체한다.
     */
    @Override
    public void migrate(Context context) throws Exception {
        String diagnostics = new ClassPathResource("db/diagnostics/account_entry_pair_anomalies.sql")
                .getContentAsString(StandardCharsets.UTF_8);
        try (var statement = context.getConnection().createStatement()) {
            statement.setMaxRows(1);
            try (var anomalies = statement.executeQuery(diagnostics)) {
                if (anomalies.next()) {
                    throw new SQLException("계좌원장 입출금 쌍 이상으로 V9를 중단합니다. 첫 UUID: "
                            + anomalies.getString("uuid_hex")
                            + ". db/diagnostics/account_entry_pair_anomalies.sql을 확인하세요.");
                }
            }
            statement.setMaxRows(0);
            statement.executeUpdate("""
                    ALTER TABLE account_entries
                        DROP INDEX idx_account_entries_03,
                        ADD CONSTRAINT uk_account_entries_uuid_type UNIQUE (tran_uuid, tran_type)
                    """);
        }
    }
}
