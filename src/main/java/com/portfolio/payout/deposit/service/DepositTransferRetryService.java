
package com.portfolio.payout.deposit.service;

import org.springframework.stereotype.Service;

import java.sql.SQLException;

@Service
public class DepositTransferRetryService {

    private static final int MAX_ATTEMPTS = 3;

    private final DepositTransferService transferService;

    public DepositTransferRetryService(
            DepositTransferService transferService
    ) {
        this.transferService = transferService;
    }

    // 이 메서드에는 @Transactional을 붙이지 않음
    public void transferWithRetry(TransferCommand command) {

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                transferService.transfer(command);
                return;

            } catch (RuntimeException e) {
                if (!isDeadlock(e) || attempt == MAX_ATTEMPTS) {
                    throw e;
                }

                backoff(attempt);
            }
        }
    }

    private boolean isDeadlock(Throwable error) {

        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {

                for (SQLException current = sql; current != null; current = current.getNextException()) {
                    if (current.getErrorCode() == 1213 && "40001".equals(current.getSQLState())) {
                        return true;
                    }
                }
            }
        }

        return false;
    }

    private void backoff(int attempt) {

        try {
            Thread.sleep(100L * attempt);

        } catch (InterruptedException e) {

            Thread.currentThread().interrupt();

            throw new IllegalStateException(
                    "거래 재시도 중 인터럽트 발생",
                    e
            );
        }
    }
}
