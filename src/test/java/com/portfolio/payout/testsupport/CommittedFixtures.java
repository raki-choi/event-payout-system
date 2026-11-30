package com.portfolio.payout.testsupport;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
    private final Map<Long, SyntheticEntry> syntheticEntries = new LinkedHashMap<>();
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

    /** 이 fixture의 지급 시도에 직접 INSERT하고 커밋한 실제 원장 행을 등록한다. */
    public void insertSyntheticEntry(long payoutId, String account, LocalDate date, int sequence, String type,
                                     long amount, String customer, UUID uuid) {
        if (owner == null || !insertedAccounts.contains(account) || !owner.customers().contains(customer)) {
            throw unsafe("합성 원장 계좌 또는 고객 소유권이 없습니다");
        }
        var inserted = transaction.execute(status -> {
            var params = ownerKeys().addValue("id", payoutId).addValue("uuid", uuid.toString());
            var owned = jdbc.queryForList("""
                    SELECT BIN_TO_UUID(tran_uuid) FROM events_payouts
                    WHERE payout_id = :id AND event_id = :event AND event_product_id = :product
                        AND customer_no IN (:customers) FOR UPDATE
                    """, params, String.class);
            if (owned.isEmpty() || (!uuid.toString().equals(owned.getFirst()) && jdbc.queryForList("""
                    SELECT payout_history_id FROM events_payouts_history
                    WHERE tran_uuid = UUID_TO_BIN(:uuid) AND payout_id = :id FOR UPDATE
                    """, params, Long.class).isEmpty())) {
                throw unsafe("합성 원장의 지급 시도 소유권 확인 실패 " + uuid);
            }
            var sql = jdbc.getJdbcOperations();
            int count = sql.update("""
                    INSERT INTO account_entries (account_no, tran_date, tran_seq, tran_type, tran_amount,
                        customer_no, tran_uuid, created_datetime, updated_datetime)
                    VALUES (?, ?, ?, ?, ?, ?, UUID_TO_BIN(?), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                    """, account, date, sequence, type, amount, customer, uuid.toString());
            if (count != 1) {
                throw unsafe("합성 원장 INSERT 결과 확인 실패 " + uuid);
            }
            Long id = sql.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            var row = jdbc.queryForMap(ENTRY_SELECT + " WHERE entry_id = :id FOR UPDATE", Map.of("id", id));
            return new SyntheticEntry(payoutId, id, row);
        });
        syntheticEntries.put(inserted.id(), inserted);
    }

    /** 등록 여부에 관계없이 실제 지급 증거 전체를 검증한다. */
    public void clean() {
        clean(Map.of());
    }

    /** 등록 행 자체가 일치하고, 그 행을 덜어낸 증거가 일반 정리 계약에 맞을 때만 정리한다. */
    public void cleanAfterSyntheticEntries() {
        clean(Map.copyOf(syntheticEntries));
    }

    private MapSqlParameterSource ownerKeys() {
        return new MapSqlParameterSource("customers", owner.customers())
                .addValue("event", owner.eventId()).addValue("product", owner.productId());
    }

    private void clean(Map<Long, SyntheticEntry> registered) {
        if (owner == null) {
            return;
        }
        try {
            cleanup.executeWithoutResult(status -> deleteOwnedRows(ownerKeys(), registered));
            owner = null;
            insertedAccounts.clear();
            syntheticEntries.clear();
        } catch (RuntimeException failure) {
            log.warn("Fixture 정리를 확정하지 못했습니다. 소유 범위 고객={}, 이벤트={}, 상품={}, 원인={}",
                    owner.customers(), owner.eventId(), owner.productId(), failure.getMessage());
            throw failure;
        }
    }

    private void deleteOwnedRows(MapSqlParameterSource keys, Map<Long, SyntheticEntry> registered) {
        // TX2와 같은 마스터 → 계좌 순서. 이후 검사도 현재 읽기와 UUID 인덱스 잠금을 사용한다.
        var payouts = owner.eventId() == null ? List.<Payout>of() : jdbc.query("""
                SELECT payout_id, HEX(tran_uuid) AS uuid, customer_no, payout_period_key, debit_account_no,
                    credit_account_no, tran_date, payout_amount, payout_status, processing_started_datetime,
                    completed_datetime FROM events_payouts
                WHERE event_id = :event AND event_product_id = :product AND customer_no IN (:customers)
                ORDER BY payout_id FOR UPDATE
                """, keys, (rs, row) -> new Payout(rs.getLong("payout_id"), rs.getString("uuid"),
                rs.getString("customer_no"), rs.getString("payout_period_key"), rs.getString("debit_account_no"),
                rs.getString("credit_account_no"), rs.getObject("tran_date", LocalDate.class),
                rs.getLong("payout_amount"), rs.getString("payout_status"),
                rs.getObject("processing_started_datetime", LocalDateTime.class),
                rs.getObject("completed_datetime", LocalDateTime.class)));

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

        var payoutIds = payouts.stream().map(Payout::id).toList();
        var payoutsByUuid = new HashMap<String, Payout>();
        if (!payouts.isEmpty()) {
            keys.addValue("payouts", payoutIds);
            String eventAccount = jdbc.queryForObject("""
                    SELECT a.account_no FROM event_main e JOIN accounts a ON a.account_no = e.event_account
                    WHERE e.event_id = :event FOR UPDATE
                    """, keys, String.class);
            for (Payout payout : payouts) {
                if (!accounts.containsKey(payout.debit()) || !payout.debit().equals(eventAccount)
                        || payout.debit().equals(payout.credit())
                        || !payout.customer().equals(accounts.get(payout.credit()))) {
                    throw unsafe("지급 계좌 또는 고객 소유권 확인 실패 " + payout.id());
                }
                for (String uuid : requireHistory(payout)) {
                    if (payoutsByUuid.putIfAbsent(uuid, payout) != null) {
                        throw unsafe("여러 지급이 UUID를 공유합니다 " + uuid);
                    }
                }
            }
        }
        var uuids = new LinkedHashSet<>(payoutsByUuid.keySet());
        if (!accounts.isEmpty()) {
            keys.addValue("ownedAccounts", accounts.keySet());
            uuids.addAll(jdbc.queryForList("""
                    SELECT HEX(tran_uuid) FROM account_entries
                    WHERE account_no IN (:ownedAccounts) FOR UPDATE
                    """, keys, String.class));
        }
        // 원장의 customer_no에는 FK가 없다. 외부 계좌에 남은 역참조도 확인한다.
        uuids.addAll(jdbc.queryForList("""
                SELECT HEX(tran_uuid) FROM account_entries WHERE customer_no IN (:customers) FOR UPDATE
                """, keys, String.class));

        var verified = new LinkedHashSet<Long>();
        for (String uuid : uuids.stream().sorted().toList()) {
            requireOwnedTransaction(uuid, accounts, payoutsByUuid.get(uuid), registered, verified);
        }
        if (!verified.equals(registered.keySet())) {
            throw unsafe("등록한 합성 원장이 누락되었거나 지급 시도가 달라졌습니다");
        }

        requireNoExternalReferences(keys, accounts.keySet(), payoutIds);
        requireNoExternalHistory(keys, payoutIds);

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

    private void requireNoExternalReferences(MapSqlParameterSource keys, Set<String> accounts, List<Long> payoutIds) {
        if (!accounts.containsAll(jdbc.queryForList("""
                SELECT account_no FROM accounts WHERE customer_no IN (:customers) FOR UPDATE
                """, keys, String.class))
                || !payoutIds.containsAll(jdbc.queryForList("""
                SELECT payout_id FROM events_payouts WHERE customer_no IN (:customers) FOR UPDATE
                """, keys, Long.class))) {
            throw unsafe("외부 계좌 또는 지급에서 고객을 참조합니다");
        }
        if (!accounts.isEmpty()) {
            for (String query : List.of(
                    "SELECT payout_id FROM events_payouts WHERE debit_account_no IN (:ownedAccounts) FOR UPDATE",
                    "SELECT payout_id FROM events_payouts WHERE credit_account_no IN (:ownedAccounts) FOR UPDATE")) {
                if (!payoutIds.containsAll(jdbc.queryForList(query, keys, Long.class))) {
                    throw unsafe("외부 지급에서 소유 계좌를 참조합니다");
                }
            }
            if (jdbc.queryForList("""
                    SELECT event_id FROM event_main WHERE event_account IN (:ownedAccounts) FOR UPDATE
                    """, keys, Long.class).stream().anyMatch(id -> !id.equals(owner.eventId()))) {
                throw unsafe("외부 이벤트에서 소유 계좌를 참조합니다");
            }
        }
        if (owner.eventId() != null && (!jdbc.queryForList("""
                SELECT event_product_id FROM event_products WHERE event_id = :event
                    AND event_product_id <> :product FOR UPDATE
                """, keys, Long.class).isEmpty() || !payoutIds.containsAll(jdbc.queryForList("""
                SELECT payout_id FROM events_payouts WHERE event_id = :event AND event_product_id = :product
                    FOR UPDATE
                """, keys, Long.class)))) {
            throw unsafe("외부 상품 또는 지급에서 소유 이벤트를 참조합니다");
        }
    }

    private void requireNoExternalHistory(MapSqlParameterSource keys, List<Long> payoutIds) {
        // V7에는 customer_no/event_product_id FK나 인덱스가 없다. RR의 전체 PRIMARY 잠금 읽기로
        // 기존 행 갱신과 새 PK의 삽입을 검사부터 삭제까지 차단한다.
        var linkedPayouts = jdbc.query("""
                SELECT payout_id, (customer_no IN (:customers) OR event_product_id = :product) AS linked
                FROM events_payouts_history FORCE INDEX (PRIMARY)
                ORDER BY payout_history_id FOR UPDATE
                """, keys, (rs, row) -> rs.getBoolean("linked") ? rs.getLong("payout_id") : null);
        if (linkedPayouts.stream().anyMatch(id -> id != null && !payoutIds.contains(id))) {
            throw unsafe("외부 지급 이력에서 소유 고객 또는 상품을 참조합니다");
        }
    }

    private Set<String> requireHistory(Payout payout) {
        boolean completed = "COMPLETED".equals(payout.status());
        if (!Set.of("PROCESSING", "FAILED", "COMPLETED").contains(payout.status())
                || completed != (payout.completed() != null)
                || (completed && payout.completed().isBefore(payout.started()))) {
            throw unsafe("정리할 수 없는 지급 상태 또는 완료 일시 " + payout.id() + " " + payout.status());
        }

        var rows = jdbc.query("""
                SELECT HEX(tran_uuid) AS uuid, attempt_no, tran_seq, tran_status, customer_no,
                    event_product_id, payout_period_key, tran_date, created_datetime
                FROM events_payouts_history WHERE payout_id = :id ORDER BY payout_history_id FOR UPDATE
                """, Map.of("id", payout.id()), (rs, row) -> new History(
                rs.getString("uuid"), rs.getLong("attempt_no"), rs.getLong("tran_seq"),
                rs.getString("tran_status"), rs.getString("customer_no"), rs.getLong("event_product_id"),
                rs.getString("payout_period_key"), rs.getObject("tran_date", LocalDate.class),
                rs.getObject("created_datetime", LocalDateTime.class)));
        if (rows.isEmpty() || !payout.uuid().equals(rows.getLast().uuid())
                || (completed && !payout.completed().equals(rows.getLast().created()))) {
            throw unsafe("현재 지급 시도의 이력, UUID 또는 완료 일시 불일치 " + payout.id());
        }

        var attempts = new LinkedHashSet<String>();
        String currentUuid = null;
        long sequence = 0;
        for (int index = 0; index < rows.size(); index++) {
            var row = rows.get(index);
            boolean first = !row.uuid().equals(currentUuid);
            boolean last = index + 1 == rows.size() || !row.uuid().equals(rows.get(index + 1).uuid());
            if (first) {
                if (!attempts.add(row.uuid()) || row.sequence() != 1 || !"PROCESSING".equals(row.status())) {
                    throw unsafe("지급 시도의 최초 PROCESSING 이력 또는 UUID 순서 불일치 " + row.uuid());
                }
                currentUuid = row.uuid();
                sequence = 0;
            }
            String expected = last ? (row.uuid().equals(payout.uuid()) ? payout.status() : "FAILED") : "PROCESSING";
            if (row.attempt() != attempts.size() || row.sequence() <= sequence || !expected.equals(row.status())
                    || !payout.customer().equals(row.customer()) || owner.productId() != row.product()
                    || !payout.period().equals(row.period()) || !payout.date().equals(row.date())) {
                throw unsafe("지급 시도 이력 상태, 순서 또는 업무 정보 불일치 " + row.uuid());
            }
            sequence = row.sequence();
        }
        return attempts;
    }

    private void requireOwnedTransaction(String uuid, Map<String, String> accounts, Payout payout,
                                         Map<Long, SyntheticEntry> registered, Set<Long> verified) {
        var params = Map.of("uuid", uuid);
        var rows = jdbc.queryForList(ENTRY_SELECT + " WHERE tran_uuid = UNHEX(:uuid) FOR UPDATE", params);
        var normalRows = new ArrayList<LedgerEntry>();
        for (var row : rows) {
            long id = ((Number) row.get("entry_id")).longValue();
            var account = (String) row.get("account_no");
            var customer = (String) row.get("customer_no");
            if (!accounts.containsKey(account) || !owner.customers().contains(customer)) {
                throw unsafe("외부 계좌 또는 고객이 연결된 금융거래 " + uuid);
            }
            var injected = registered.get(id);
            if (injected == null) {
                normalRows.add(new LedgerEntry(account, customer, (String) row.get("tran_type"),
                        ((Number) row.get("tran_amount")).longValue(), ((java.sql.Date) row.get("tran_date")).toLocalDate()));
            } else if (payout != null && injected.payoutId() == payout.id() && injected.row().equals(row)) {
                verified.add(id);
            } else {
                throw unsafe("등록한 합성 원장이 변경되었거나 소유권이 불명확합니다 " + id);
            }
        }

        // FK에 나타나지 않는 UUID 역참조도 잠근다. 같은 fixture의 별도 지급도 다른 거래다.
        for (String query : List.of(
                "SELECT payout_id FROM events_payouts WHERE tran_uuid = UNHEX(:uuid) FOR UPDATE",
                "SELECT payout_id FROM events_payouts_history WHERE tran_uuid = UNHEX(:uuid) FOR UPDATE")) {
            if (jdbc.queryForList(query, params, Long.class).stream()
                    .anyMatch(id -> payout == null || id != payout.id())) {
                throw unsafe("외부 지급 마스터 또는 지급 이력과 연결된 금융거래 " + uuid);
            }
        }

        if (payout == null) {
            if (!completePair(normalRows, accounts)) {
                throw unsafe("입출금 원장 쌍을 확인할 수 없는 금융거래 " + uuid);
            }
        } else if ("COMPLETED".equals(payout.status()) && payout.uuid().equals(uuid)) {
            if (!completePair(normalRows, accounts) || normalRows.stream().anyMatch(row ->
                    !row.date().equals(payout.date()) || ("DEBIT".equals(row.type())
                            ? !row.account().equals(payout.debit()) || row.amount() != -payout.amount()
                            : !row.account().equals(payout.credit()) || row.amount() != payout.amount()))) {
                throw unsafe("완료 지급의 입출금원장이 지급 정보와 일치하지 않습니다 " + uuid);
            }
        } else if (!normalRows.isEmpty()) {
            throw unsafe("미지급 시도에 입출금원장이 존재합니다 " + uuid);
        }
    }

    private static boolean completePair(List<LedgerEntry> rows, Map<String, String> accounts) {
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

    private static final String ENTRY_SELECT = """
            SELECT entry_id, HEX(tran_uuid) AS uuid, account_no, customer_no, tran_type, tran_amount,
                tran_date, tran_seq, created_datetime, updated_datetime FROM account_entries
            """;

    private record Payout(long id, String uuid, String customer, String period, String debit, String credit,
                          LocalDate date, long amount, String status, LocalDateTime started, LocalDateTime completed) {}

    private record History(String uuid, long attempt, long sequence, String status, String customer, long product,
                           String period, LocalDate date, LocalDateTime created) {}

    private record LedgerEntry(String account, String customer, String type, long amount, LocalDate date) {}

    private record SyntheticEntry(long payoutId, long id, Map<String, Object> row) {}

    public record Owner(List<String> customers, Long eventId, Long productId) {
        public Owner {
            customers = List.copyOf(customers);
        }

        public Owner(String customer) {
            this(List.of(customer), null, null);
        }
    }
}
