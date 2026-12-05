package com.portfolio.payout.event.service;

import jakarta.persistence.PersistenceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.UUID;

import static com.portfolio.payout.event.service.PayoutReconciliationResult.Outcome.OUTCOME_UNKNOWN;
import static com.portfolio.payout.event.service.PayoutReconciliationResult.Outcome.PAYOUT_BUSY;
import static com.portfolio.payout.event.service.PayoutReconciliationResult.Reason.DATABASE_OR_COMMIT_UNCONFIRMED;
import static com.portfolio.payout.event.service.PayoutReconciliationResult.Reason.MASTER_LOCK_CONTENDED;

@Service
public class PayoutReconciliationService {

    private static final int MYSQL_ER_LOCK_NOWAIT = 3572;
    private static final Logger log = LoggerFactory.getLogger(PayoutReconciliationService.class);

    private final PayoutReconciliationTransaction transaction;

    /** TX4의 커밋·롤백을 마친 뒤 판정할 수 있게 별도 트랜잭션 빈을 연결한다. */
    PayoutReconciliationService(PayoutReconciliationTransaction transaction) {
        this.transaction = transaction;
    }

    /**
     * 신뢰된 내부 호출자의 대사 요청을 별도 TX4에 전달한다.
     * 최초 NOWAIT 경합과 전체 롤백이 확인된 경우만 PAYOUT_BUSY를 반환한다.
     */
    @Transactional(propagation = Propagation.NEVER)
    public PayoutReconciliationResult reconcile(String customerNo, long payoutId, UUID targetUuid,
                                                Instant receivedAt, Integer expectedAttemptNo) {
        if (customerNo == null || customerNo.isBlank() || customerNo.length() > 20 || payoutId <= 0
                || (expectedAttemptNo != null && expectedAttemptNo <= 0)) {
            throw new IllegalArgumentException("검증된 고객번호와 유효한 지급 식별자가 필요합니다.");
        }
        Objects.requireNonNull(targetUuid, "대상 거래 UUID 필수");
        Objects.requireNonNull(receivedAt, "고객 요청 접수시각 필수");
        var observation = new PayoutReconciliationTransaction.LockObservation();
        try {
            return transaction.reconcile(customerNo, payoutId, targetUuid, receivedAt, expectedAttemptNo, observation);
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            if (observation.rolledBackLookupFailure(failure) && isMysqlNowaitContention(failure)) {
                return new PayoutReconciliationResult(PAYOUT_BUSY, MASTER_LOCK_CONTENDED,
                        payoutId, targetUuid, null, null, null);
            }
            // 커밋 또는 롤백 경로에 장애가 있으면 해당 호출의 결과를 보류한다.
            log.warn("TX4 지급 대사 확인 실패 (지급 ID {}, 대상 UUID {}, 예외 {})",
                    payoutId, targetUuid, failure.getClass().getSimpleName());
            return new PayoutReconciliationResult(OUTCOME_UNKNOWN, DATABASE_OR_COMMIT_UNCONFIRMED,
                    payoutId, targetUuid, null, null, null);
        }
    }

    /**
     * 원인과 JDBC 연결 예외를 살펴 MySQL 3572를 확인한다.
     * 다른 SQL 오류나 연결 오류, 억제된 예외가 섞이면 단순 경합 판정을 보류한다.
     */
    private boolean isMysqlNowaitContention(Throwable failure) {
        var pending = new ArrayDeque<Throwable>();
        var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        pending.add(failure);
        boolean foundNowait = false;
        while (!pending.isEmpty()) {
            var cause = pending.remove();
            if (!seen.add(cause)) {
                continue;
            }
            if (cause.getSuppressed().length != 0) {
                return false;
            }
            if (cause instanceof SQLException sql) {
                int code = sql.getErrorCode();
                String sqlState = sql.getSQLState();
                if ((code != 0 && code != MYSQL_ER_LOCK_NOWAIT)
                        || (sqlState != null && sqlState.startsWith("08"))) {
                    return false;
                }
                foundNowait |= code == MYSQL_ER_LOCK_NOWAIT;
                if (sql.getNextException() != null) {
                    pending.add(sql.getNextException());
                }
            }
            if (cause.getCause() != null) {
                pending.add(cause.getCause());
            }
        }
        return foundNowait;
    }
}
