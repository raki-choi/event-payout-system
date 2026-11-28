package com.portfolio.payout.testsupport;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 독립 트랜잭션이 필요한 테스트의 fixture를 관리한다. FK로 연결된 소유 데이터만 한 TX에서 정리한다. */
public final class CommittedFixtures {

    private static final Logger log = LoggerFactory.getLogger(CommittedFixtures.class);

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final Set<String> insertedAccounts = new LinkedHashSet<>();

    private Owner owner;

    public CommittedFixtures(JdbcTemplate jdbc) {
        this.jdbc = new NamedParameterJdbcTemplate(jdbc);
        transaction = new TransactionTemplate(new JdbcTransactionManager(jdbc.getDataSource()));
    }

    /** 등록할 고객은 이 콜백에서 INSERT에 성공한 고객이어야 한다. */
    public void create(Supplier<Owner> setup) {
        try {
            owner = transaction.execute(status -> setup.get());
        } catch (RuntimeException failure) {
            log.warn("Fixture 준비 커밋을 확인하지 못했습니다. 정리를 건너뜁니다.");
            throw failure;
        }
    }

    /** INSERT 성공 후에만 호출한다. 준비 중의 계좌 ID는 준비 전체가 커밋된 후에만 신뢰한다. */
    public void accountInserted(String accountNo) {
        insertedAccounts.add(accountNo);
    }

    public void clean() {
        if (owner == null) {
            return;
        }
        var keys = new MapSqlParameterSource("customers", owner.customers())
                .addValue("accounts", insertedAccounts)
                .addValue("event", owner.eventId()).addValue("product", owner.productId());
        try {
            transaction.executeWithoutResult(status -> deleteOwnedRows(keys));
            owner = null;
            insertedAccounts.clear();
        } catch (RuntimeException failure) {
            log.warn("Fixture 정리를 확정하지 못했습니다. 소유 범위 고객={}, 이벤트={}, 상품={}",
                    owner.customers(), owner.eventId(), owner.productId());
            throw failure;
        }
    }

    private void deleteOwnedRows(MapSqlParameterSource keys) {
        if (owner.eventId() != null) {
            // 지급 마스터의 복합 FK와 신규 고객 PK가 동시에 일치하는 실제 지급 ID만 선택한다.
            var payouts = jdbc.queryForList("""
                    SELECT payout_id FROM events_payouts
                    WHERE event_id = :event AND event_product_id = :product AND customer_no IN (:customers)
                    FOR UPDATE
                    """, keys, Long.class);
            if (!payouts.isEmpty()) {
                keys.addValue("payouts", payouts);
                jdbc.update("DELETE FROM events_payouts_history WHERE payout_id IN (:payouts)", keys);
                jdbc.update("DELETE FROM events_payouts WHERE payout_id IN (:payouts)", keys);
            }
            jdbc.update("DELETE FROM event_products WHERE event_id = :event AND event_product_id = :product", keys);
            jdbc.update("DELETE FROM event_main WHERE event_id = :event", keys);
        }
        if (!insertedAccounts.isEmpty()) {
            var accounts = jdbc.queryForList("""
                    SELECT account_no FROM accounts
                    WHERE account_no IN (:accounts) AND customer_no IN (:customers) FOR UPDATE
                    """, keys, String.class);
            if (!accounts.isEmpty()) {
                keys.addValue("ownedAccounts", accounts);
                // 거래원장의 account_no FK는 준비 시 생성한 계좌의 PK를 참조한다.
                jdbc.update("DELETE FROM account_entries WHERE account_no IN (:ownedAccounts)", keys);
                jdbc.update("DELETE FROM accounts WHERE account_no IN (:ownedAccounts)", keys);
            }
        }
        // 외부 데이터의 FK가 남아 있으면 여기서 실패하며 앞선 정리도 함께 롤백된다.
        jdbc.update("DELETE FROM customers WHERE customer_no IN (:customers)", keys);
    }

    public record Owner(List<String> customers, Long eventId, Long productId) {
        public Owner {
            customers = List.copyOf(customers);
        }

        public Owner(String customer) {
            this(List.of(customer), null, null);
        }
    }
}
