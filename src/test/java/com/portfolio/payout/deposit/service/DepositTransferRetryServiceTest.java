
package com.portfolio.payout.deposit.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.sql.SQLException;
import java.time.LocalDate;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DepositTransferRetryServiceTest {

    @Mock
    private DepositTransferService transferService;

    private TransferCommand command() {
        return new TransferCommand(
                "A001",
                "B001",
                1_000L,
                UUID.randomUUID(),
                LocalDate.of(2026, 11, 17)
        );
    }

    @Test //데드락 발생 이후 재거래 정상 테스트
    void retryDeadlockThenSucceed() {

        TransferCommand command = command();

        SQLException sql = new SQLException(
                "Deadlock found",
                "40001",
                1213
        );

        RuntimeException deadlock =
                new IllegalStateException(
                        "DB deadlock",
                        sql
                );

        // 첫 호출 실패, 두 번째 호출 성공
        doThrow(deadlock)
                .doNothing()
                .when(transferService)
                .transfer(command);

        DepositTransferRetryService retryService = new DepositTransferRetryService(transferService);
        retryService.transferWithRetry(command);

        verify(transferService, times(2)).transfer(command);
    }

    @Test //데드락 3회 거래 불능 테스트
    void stopAfterThreeDeadlocks() {

        TransferCommand command = command();

        SQLException sql = new SQLException(
                "Deadlock found",
                "40001",
                1213
        );

        doThrow(new IllegalStateException(sql))
                .when(transferService)
                .transfer(command);

        DepositTransferRetryService retryService = new DepositTransferRetryService(transferService);

        assertThatThrownBy(() -> retryService.transferWithRetry(command)).isInstanceOf(IllegalStateException.class);

        verify(transferService, times(3)).transfer(command);
    }

    @Test //데드락 이외의 기타 오류 발생 테스트
    void doNotRetryBusinessError() {

        TransferCommand command = command();

        doThrow(new IllegalStateException("잔액 부족"))
                .when(transferService)
                .transfer(command);

        DepositTransferRetryService retryService =
                new DepositTransferRetryService(
                        transferService
                );

        assertThatThrownBy(() ->
                retryService.transferWithRetry(command)
        ).isInstanceOf(IllegalStateException.class);

        verify(transferService, times(1)).transfer(command);
    }

}
