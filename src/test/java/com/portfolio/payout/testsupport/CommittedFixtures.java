package com.portfolio.payout.testsupport;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.UUID;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 독립 트랜잭션이 필요한 테스트의 fixture를 관리한다. FK로 연결된 소유 데이터만 한 TX에서 정리한다. */
public final class CommittedFixtures {

    private static final Logger log = LoggerFactory.getLogger(CommittedFixtures.class);

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final Set<Long> syntheticEntries = new LinkedHashSet<>();
    private final TransactionTemplate cleanup;
    private final Set<String> insertedAccounts = new LinkedHashSet<>();

    private Owner owner;

    public CommittedFixtures(JdbcTemplate jdbc) {
        this.jdbc = new NamedParameterJdbcTemplate(jdbc);
        var manager = new JdbcTransactionManager(jdbc.getDataSource());
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        cleanup = new TransactionTemplate(manager);
        cleanup.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        cleanup.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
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

    /** 대사 실패 시험이 직접 만든 비정상 원장의 소유권을 INSERT 결과로만 등록한다. */
    public void insertSyntheticEntry(String account, LocalDate date, int sequence, String type, long amount,
                                     String customer, UUID uuid) {
        if (owner == null || !insertedAccounts.contains(account) || !owner.customers().contains(customer)) {
            throw unsafe("합성 원장 계좌 또는 고객 소유권이 없습니다");
        }
        var id = transaction.execute(status -> {
            var sql = jdbc.getJdbcOperations();
            sql.update("""
                    INSERT INTO account_entries (account_no, tran_date, tran_seq, tran_type, tran_amount,
                        customer_no, tran_uuid, created_datetime, updated_datetime)
                    VALUES (?, ?, ?, ?, ?, ?, UUID_TO_BIN(?), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                    """, account, date, sequence, type, amount, customer, uuid.toString());
            return sql.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        });
        syntheticEntries.add(id);
    }

    public void clean() {
        if (owner == null) {
            return;
        }
        var keys = new MapSqlParameterSource("customers", owner.customers())
                .addValue("accounts", insertedAccounts)
                .addValue("event", owner.eventId()).addValue("product", owner.productId());
        try {
            cleanup.executeWithoutResult(status -> deleteOwnedRows(keys));
            owner = null;
            insertedAccounts.clear();
            syntheticEntries.clear();
        } catch (RuntimeException failure) {
            log.warn("Fixture 정리를 확정하지 못했습니다. 소유 범위 고객={}, 이벤트={}, 상품={}, 원인={}",
                    owner.customers(), owner.eventId(), owner.productId(), failure.getMessage());
            throw failure;
        }
    }

    private void deleteOwnedRows(MapSqlParameterSource keys) {
        // TX2와 같은 마스터 → 계좌 순서. 이후 검사도 현재 읽기와 UUID 인덱스 잠금을 사용한다.
        var payouts = owner.eventId() == null ? List.<Long>of() : jdbc.queryForList("""
                SELECT payout_id FROM events_payouts
                WHERE event_id = :event AND event_product_id = :product AND customer_no IN (:customers)
                ORDER BY payout_id FOR UPDATE
                """, keys, Long.class);

        var accounts = new HashMap<String, String>();
        for (String account : insertedAccounts.stream().sorted().toList()) {
            var rows = jdbc.queryForList("""
                    SELECT customer_no FROM accounts WHERE account_no = :account FOR UPDATE
                    """, Map.of("account", account), String.class);
            if (rows.size() != 1 || !owner.customers().contains(rows.getFirst())) {
                throw unsafe("계좌 소유권 확인 실패 " + account);
            }
            accounts.put(account, rows.getFirst());
        }

        var uuids = new LinkedHashSet<String>();
        if (!payouts.isEmpty()) {
            keys.addValue("payouts", payouts);
            jdbc.queryForList("""
                    SELECT HEX(tran_uuid) AS uuid, debit_account_no, credit_account_no
                    FROM events_payouts WHERE payout_id IN (:payouts) FOR UPDATE
                    """, keys).forEach(row -> {
                if (!accounts.containsKey(row.get("debit_account_no")) ||
                        !accounts.containsKey(row.get("credit_account_no"))) {
                    throw unsafe("지급의 출금 또는 입금 계좌 소유권 확인 실패 " + row.get("uuid"));
                }
                uuids.add((String) row.get("uuid"));
            });
            jdbc.queryForList("""
                    SELECT HEX(tran_uuid) AS uuid, customer_no, event_product_id
                    FROM events_payouts_history WHERE payout_id IN (:payouts) FOR UPDATE
                    """, keys).forEach(row -> {
                if (!owner.customers().contains(row.get("customer_no")) ||
                        !owner.productId().equals(row.get("event_product_id"))) {
                    throw unsafe("지급 이력 소유권 확인 실패 " + row.get("uuid"));
                }
                uuids.add((String) row.get("uuid"));
            });
        }
        if (!accounts.isEmpty()) {
            keys.addValue("ownedAccounts", accounts.keySet());
            uuids.addAll(jdbc.queryForList("""
                    SELECT HEX(tran_uuid) FROM account_entries
                    WHERE account_no IN (:ownedAccounts) FOR UPDATE
                    """, keys, String.class));
        }
        for (String uuid : uuids.stream().sorted().toList()) {
            requireOwnedTransaction(uuid, accounts, payouts);
        }

        if (!payouts.isEmpty()) {
            jdbc.update("DELETE FROM events_payouts_history WHERE payout_id IN (:payouts)", keys);
            jdbc.update("DELETE FROM events_payouts WHERE payout_id IN (:payouts)", keys);
        }
        if (owner.eventId() != null) {
            jdbc.update("DELETE FROM event_products WHERE event_id = :event AND event_product_id = :product", keys);
            jdbc.update("DELETE FROM event_main WHERE event_id = :event", keys);
        }
        if (!accounts.isEmpty()) {
            jdbc.update("DELETE FROM account_entries WHERE account_no IN (:ownedAccounts)", keys);
            jdbc.update("DELETE FROM accounts WHERE account_no IN (:ownedAccounts)", keys);
        }
        // 외부 데이터의 FK가 남아 있으면 여기서 실패하며 앞선 정리도 함께 롤백된다.
        jdbc.update("DELETE FROM customers WHERE customer_no IN (:customers)", keys);
    }

    private void requireOwnedTransaction(String uuid, Map<String, String> accounts, List<Long> payouts) {
        var params = Map.of("uuid", uuid);
        var rows = jdbc.query("""
                SELECT entry_id, account_no, customer_no, tran_type, tran_amount, tran_date
                FROM account_entries WHERE tran_uuid = UNHEX(:uuid) FOR UPDATE
                """, params, (rs, row) -> new LedgerEntry(rs.getLong("entry_id"), rs.getString("account_no"),
                        rs.getString("customer_no"), rs.getString("tran_type"), rs.getLong("tran_amount"),
                        rs.getObject("tran_date", LocalDate.class)));
        if (rows.stream().anyMatch(row -> !accounts.containsKey(row.account()) ||
                !owner.customers().contains(row.customer()))) {
            throw unsafe("외부 계좌 또는 고객이 연결된 금융거래 " + uuid);
        }
        if (!rows.isEmpty() && !rows.stream().allMatch(row -> syntheticEntries.contains(row.id()))
                && !completePair(rows, accounts)) {
            throw unsafe("입출금 원장 쌍을 확인할 수 없는 금융거래 " + uuid);
        }

        // FK에 나타나지 않는 UUID의 역참조도 확인한다. RR에서 잠금 읽기가 인덱스 범위를 보호한다.
        for (String query : List.of(
                "SELECT payout_id FROM events_payouts WHERE tran_uuid = UNHEX(:uuid) FOR UPDATE",
                "SELECT payout_id FROM events_payouts_history WHERE tran_uuid = UNHEX(:uuid) FOR UPDATE")) {
            if (!payouts.containsAll(jdbc.queryForList(query, params, Long.class))) {
                throw unsafe("외부 지급 마스터 또는 지급 이력과 연결된 금융거래 " + uuid);
            }
        }
    }

    private boolean completePair(List<LedgerEntry> rows, Map<String, String> accounts) {
        if (rows.size() != 2 || rows.stream().anyMatch(row -> !row.customer().equals(accounts.get(row.account())))) {
            return false;
        }
        var debit = rows.getFirst().type().equals("DEBIT") ? rows.getFirst() : rows.getLast();
        var credit = debit == rows.getFirst() ? rows.getLast() : rows.getFirst();
        return debit.type().equals("DEBIT") && debit.amount() < 0 && credit.type().equals("CREDIT")
                && credit.amount() > 0 && debit.amount() == -credit.amount()
                && !debit.account().equals(credit.account()) && debit.date().equals(credit.date());
    }

    private static DataIntegrityViolationException unsafe(String reason) {
        return new DataIntegrityViolationException("Fixture 정리 거부: " + reason);
    }

    private record LedgerEntry(long id, String account, String customer, String type, long amount, LocalDate date) {}

    public record Owner(List<String> customers, Long eventId, Long productId) {
        public Owner {
            customers = List.copyOf(customers);
        }

        public Owner(String customer) {
            this(List.of(customer), null, null);
        }
    }
}
