
package com.portfolio.payout.deposit.service;

import java.time.LocalDate;
import java.util.*;

public record TransferCommand(
        String fromAccountNo,
        String toAccountNo,
        long amount,
        UUID tranUuid,
        LocalDate tranDate
) {

    public TransferCommand {

        Objects.requireNonNull(fromAccountNo);
        Objects.requireNonNull(toAccountNo);
        Objects.requireNonNull(tranUuid);
        Objects.requireNonNull(tranDate);

        if (fromAccountNo.isBlank()
                || toAccountNo.isBlank()) {
            throw new IllegalArgumentException(
                    "계좌번호가 비어 있습니다."
            );
        }

        if (fromAccountNo.equals(toAccountNo)) {
            throw new IllegalArgumentException(
                    "출금계좌와 입금계좌가 같습니다."
            );
        }

        if (amount <= 0) {
            throw new IllegalArgumentException(
                    "이체금액은 0보다 커야 합니다."
            );
        }
    }
}
