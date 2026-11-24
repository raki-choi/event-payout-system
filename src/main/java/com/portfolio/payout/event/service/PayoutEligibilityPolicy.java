package com.portfolio.payout.event.service;

import com.portfolio.payout.common.customer.domain.Customer;
import com.portfolio.payout.common.customer.repository.CustomerRepository;
import com.portfolio.payout.deposit.domain.Account;
import com.portfolio.payout.deposit.repository.AccountRepository;
import com.portfolio.payout.event.domain.EventMain;
import com.portfolio.payout.event.domain.EventProduct;
import com.portfolio.payout.event.repository.EventMainRepository;
import com.portfolio.payout.event.repository.EventProductRepository;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.LocalTime;

@Component
class PayoutEligibilityPolicy {

    private static final LocalTime CHECK_IN_CUTOFF = LocalTime.of(23, 56);

    private final CustomerRepository customers;
    private final AccountRepository accounts;
    private final EventMainRepository events;
    private final EventProductRepository products;

    PayoutEligibilityPolicy(CustomerRepository customers, AccountRepository accounts,
                            EventMainRepository events, EventProductRepository products) {
        this.customers = customers;
        this.accounts = accounts;
        this.events = events;
        this.products = products;
    }

    EligiblePayout verify(PayoutClaimAttempt attempt) {
        if (!attempt.businessTime().toLocalTime().isBefore(CHECK_IN_CUTOFF)) {
            throw new IllegalArgumentException("일일 출석체크 접수 마감 시간입니다.");
        }

        EventProduct product = products.findById(attempt.productId())
                .filter(p -> "ACTIVE".equals(p.getProductStatus()) && "DAILY".equals(p.getPayoutCycle()))
                .orElseThrow(() -> new IllegalArgumentException("활성 일일 지급 상품이 아닙니다."));
        EventMain event = events.findById(product.getEventId())
                .orElseThrow(() -> new IllegalArgumentException("지급 이벤트가 존재하지 않습니다."));
        LocalDateTime now = attempt.receivedAtUtc();
        if (!"ACTIVE".equals(event.getEventStatus()) || now.isBefore(event.getEventStartDatetime())
                || !now.isBefore(event.getEventEndDatetime())) {
            throw new IllegalArgumentException("지급 이벤트가 운영 중이 아닙니다.");
        }

        Customer customer = customers.findById(attempt.customerNo())
                .filter(c -> "ACTIVE".equals(c.getStatus()))
                .orElseThrow(() -> new IllegalArgumentException("활성 고객이 아닙니다."));
        String creditAccount = accounts.findByCustomerNo(customer.getCustomerNo()).stream()
                .filter(account -> "ACTIVE".equals(account.getStatus()))
                .map(Account::getAccountNo)
                .min(String::compareTo)
                .orElseThrow(() -> new IllegalArgumentException("본인 소유의 활성 계좌가 없습니다."));
        String debitAccount = accounts.findStoredAccountNo(event.getEventAccount())
                .orElseThrow(() -> new IllegalArgumentException("출금계좌가 존재하지 않습니다."));
        if (debitAccount.equals(creditAccount)) {
            throw new IllegalArgumentException("출금계좌와 수취계좌는 달라야 합니다.");
        }
        if (product.getPayoutMaxAmount() <= 0) {
            throw new IllegalStateException("지급 상한금액은 0보다 커야 합니다.");
        }
        return new EligiblePayout(event.getEventId(), customer.getCustomerNo(), debitAccount,
                creditAccount, product.getPayoutMaxAmount());
    }

    record EligiblePayout(long eventId, String customerNo, String debitAccount, String creditAccount,
                          long maxAmount) {
    }
}
