
package com.portfolio.payout.deposit.service;

import com.portfolio.payout.deposit.domain.Account;
import com.portfolio.payout.deposit.domain.AccountEntry;
import com.portfolio.payout.deposit.repository.AccountRepository;
import com.portfolio.payout.deposit.repository.AccountEntryRepository;

import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

@Service
public class DepositTransferService {

    private static final int MYSQL_DUPLICATE_KEY = 1062;

    private final AccountRepository accountRepository;
    private final AccountEntryRepository entryRepository;

    /** 잔액과 거래내역을 같은 트랜잭션에서 처리할 계좌·거래내역 저장소를 연결한다. */
    public DepositTransferService(
            AccountRepository accountRepository,
            AccountEntryRepository entryRepository
    ) {
        this.accountRepository = accountRepository;
        this.entryRepository = entryRepository;
    }

    /**
     * 두 계좌의 잔액 변경과 입출금 원장 쌍을 하나의 트랜잭션에 기록한다.
     * 지급 TX2에서 호출하면 해당 트랜잭션에 참여해 지급완료 기록까지 함께 확정된다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void transfer(TransferCommand command) {

        Map<String, Account> accounts = lockAccounts(command);

        Account fromAccount = accounts.get(command.fromAccountNo());
        Account toAccount = accounts.get(command.toAccountNo());

        validateDuplicateTransaction(command.tranUuid());

        LocalDateTime now =
                LocalDateTime.now(Clock.systemUTC());

        fromAccount.withdraw(command.amount(), now);
        toAccount.deposit(command.amount(), now);

        saveAccountEntries(fromAccount, toAccount, command, now);

    }

    /** 서로 반대 방향의 이체도 같은 순서로 잠그도록 두 계좌를 계좌번호 오름차순으로 잠근다. */
    private Map<String, Account> lockAccounts(
            TransferCommand command
    ) {
        List<String> accountNoList = new ArrayList<>(
                List.of(
                        command.fromAccountNo(),
                        command.toAccountNo()
                )
        );

        Collections.sort(accountNoList);

        Map<String, Account> accounts = new HashMap<>();

        for (String accountNo : accountNoList) {
            accounts.put(accountNo, lockAccount(accountNo));
        }

        return accounts;
    }

    /** 참여 계좌가 존재하고 쓰기 잠금을 확보한 경우에만 잔액 처리로 진행한다. */
    private Account lockAccount(String accountNo) {
        return accountRepository
                .findByAccountNoForUpdate(accountNo)
                .orElseThrow(() ->
                        new IllegalArgumentException(
                                "계좌가 존재하지 않습니다: " + accountNo
                        )
                );
    }

    /**
     * 이미 원장에 기록된 이체를 잔액 변경 전에 걸러낸다.
     * 서로 다른 계좌 쌍에서 같은 UUID로 경쟁하면 원장의 UNIQUE 제약으로 최종 충돌을 감지한다.
     */
    private void validateDuplicateTransaction(UUID tranUuid) {
        if (entryRepository.existsByTranUuid(tranUuid)) {
            throw new TransferConflictException(TransferConflictException.Reason.DUPLICATE_UUID, null);
        }
    }

    /**
     * 잠근 각 계좌에서 순번을 채번하고 한 UUID에 출금 음수·입금 양수 내역을 기록한다.
     * 두 행을 flush해 원장 제약 위반을 이체 경계에서 분류한다.
     */
    private void saveAccountEntries(
            Account fromAccount,
            Account toAccount,
            TransferCommand command,
            LocalDateTime now
    ) {
        int fromSeq = nextTranSeq(
                fromAccount.getAccountNo(),
                command.tranDate()
        );

        int toSeq = nextTranSeq(
                toAccount.getAccountNo(),
                command.tranDate()
        );

        AccountEntry debit = createEntry(
                fromAccount,
                command,
                fromSeq,
                "DEBIT",
                -command.amount(),
                now
        );

        AccountEntry credit = createEntry(
                toAccount,
                command,
                toSeq,
                "CREDIT",
                command.amount(),
                now
        );

        try {
            entryRepository.saveAllAndFlush(List.of(debit, credit));
        } catch (DataIntegrityViolationException failure) {
            throw classifyLedgerConflict(failure);
        }
    }

    /**
     * MySQL 중복 키의 실제 제약명으로 UUID 충돌과 계좌별 순번 충돌을 구분한다.
     * 기타 무결성 오류는 기존 예외를 전달한다.
     */
    private RuntimeException classifyLedgerConflict(DataIntegrityViolationException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConstraintViolationException violation
                    && violation.getErrorCode() == MYSQL_DUPLICATE_KEY) {
                var key = violation.getConstraintName();
                if ("uk_account_entries_uuid_type".equals(key)
                        || "account_entries.uk_account_entries_uuid_type".equals(key)) {
                    return new TransferConflictException(TransferConflictException.Reason.DUPLICATE_UUID, failure);
                }
                if ("idx_account_entries_01".equals(key)
                        || "account_entries.idx_account_entries_01".equals(key)) {
                    return new TransferConflictException(TransferConflictException.Reason.DUPLICATE_ACCOUNT_SEQUENCE, failure);
                }
            }
        }
        return failure;
    }

    /** 잠근 계좌의 업무일별 최대 순번에서 다음 값을 발급한다. 정수 범위를 넘으면 발급을 중단한다. */
    private int nextTranSeq(
            String accountNo,
            LocalDate tranDate
    ) {
        int maxSeq = entryRepository.findMaxTranSeq(
                accountNo,
                tranDate
        );

        return Math.addExact(maxSeq, 1);
    }

    /** 계좌 소유자와 이체 식별 정보를 함께 기록해 대사에서 각 입출금 내역을 원거래와 맞춰 볼 수 있게 한다. */
    private AccountEntry createEntry(
            Account account,
            TransferCommand command,
            int tranSeq,
            String tranType,
            long tranAmount,
            LocalDateTime now
    ) {
        return new AccountEntry(
                account.getAccountNo(),
                command.tranDate(),
                tranSeq,
                tranType,
                tranAmount,
                account.getCustomerNo(),
                command.tranUuid(),
                now
        );
    }
}
