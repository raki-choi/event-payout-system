package com.portfolio.payout.testsupport;

import java.time.LocalDate;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Commits test setup independently and keeps all committed rows as evidence. */
public final class CommittedFixtures {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public CommittedFixtures(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        transaction = new TransactionTemplate(new JdbcTransactionManager(jdbc.getDataSource()));
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void create(Runnable setup) {
        transaction.executeWithoutResult(status -> setup.run());
    }

    /** Inserts deliberately synthetic ledger evidence for a financial test. */
    public void insertSyntheticEntry(String account, LocalDate date, int sequence, String type,
                                     long amount, String customer, UUID uuid) {
        create(() -> jdbc.update("""
                INSERT INTO account_entries (account_no, tran_date, tran_seq, tran_type, tran_amount,
                    customer_no, tran_uuid, created_datetime, updated_datetime)
                VALUES (?, ?, ?, ?, ?, ?, UUID_TO_BIN(?), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, account, date, sequence, type, amount, customer, uuid.toString()));
    }
}
