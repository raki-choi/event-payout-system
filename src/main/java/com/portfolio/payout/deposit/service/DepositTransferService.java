
package com.portfolio.payout.deposit.service;

import com.portfolio.payout.deposit.domain.Account;
import com.portfolio.payout.deposit.domain.AccountEntry;
import com.portfolio.payout.deposit.repository.AccountRepository;
import com.portfolio.payout.deposit.repository.AccountEntryRepository;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

@Service
public class DepositTransferService {

    private final AccountRepository accountRepository;
    private final AccountEntryRepository entryRepository;

    public DepositTransferService(
            AccountRepository accountRepository,
            AccountEntryRepository entryRepository
    ) {
        this.accountRepository = accountRepository;
        this.entryRepository = entryRepository;
    }

    // 금융거래 전체 처리
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void transfer(TransferCommand command) {

        // 1. 출금·입금 계좌 잠금
        Map<String, Account> accounts = lockAccounts(command);

        Account fromAccount = accounts.get(command.fromAccountNo());
        Account toAccount = accounts.get(command.toAccountNo());

        // 2. 중복거래 검증
        validateDuplicateTransaction(command.tranUuid());

        LocalDateTime now =
                LocalDateTime.now(Clock.systemUTC());

        // 3. ACCOUNTS 잔액 변경
        fromAccount.withdraw(command.amount(), now);    //지급
        toAccount.deposit(command.amount(), now);       //입금

        // 4. ACCOUNT_ENTRIES 거래내역 처리
        saveAccountEntries(fromAccount, toAccount, command, now);

        // 정상 종료 시 전체 COMMIT
    }

    // 계좌번호 오름차순 정렬 및 잠금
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

    // 개별 계좌 배타적 잠금
    private Account lockAccount(String accountNo) {
        return accountRepository
                .findByAccountNoForUpdate(accountNo)
                .orElseThrow(() ->
                        new IllegalArgumentException(
                                "계좌가 존재하지 않습니다: " + accountNo
                        )
                );
    }

    // 금융거래 UUID 중복 확인
    private void validateDuplicateTransaction(UUID tranUuid) {
        if (entryRepository.existsByTranUuid(tranUuid)) {
            throw new IllegalStateException(
                    "이미 처리된 거래번호입니다."
            );
        }
    }

    // 수신거래내역 처리
    private void saveAccountEntries(
            Account fromAccount,
            Account toAccount,
            TransferCommand command,
            LocalDateTime now
    ) {
        // 계좌별 거래순번 발급
        int fromSeq = nextTranSeq(
                fromAccount.getAccountNo(),
                command.tranDate()
        );

        int toSeq = nextTranSeq(
                toAccount.getAccountNo(),
                command.tranDate()
        );

        // 출금 거래내역
        AccountEntry debit = createEntry(
                fromAccount,
                command,
                fromSeq,
                "DEBIT",
                -command.amount(),
                now
        );

        // 입금 거래내역
        AccountEntry credit = createEntry(
                toAccount,
                command,
                toSeq,
                "CREDIT",
                command.amount(),
                now
        );

        entryRepository.saveAllAndFlush(
                List.of(debit, credit)
        );
    }

    // 계좌별·거래일자별 다음 순번 조회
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

    // 거래내역 Entity 생성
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
