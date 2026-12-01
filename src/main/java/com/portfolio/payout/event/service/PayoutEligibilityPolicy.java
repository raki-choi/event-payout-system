package com.portfolio.payout.event.service;

import com.portfolio.payout.common.customer.domain.Customer;
import com.portfolio.payout.common.customer.repository.CustomerRepository;
import com.portfolio.payout.deposit.domain.Account;
import com.portfolio.payout.deposit.repository.AccountRepository;
import com.portfolio.payout.event.domain.EventMain;
import com.portfolio.payout.event.domain.EventPayout;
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

    /** 지급 자격과 실제 출금·수취계좌를 확인하는 원장 저장소를 연결한다. */
    PayoutEligibilityPolicy(CustomerRepository customers, AccountRepository accounts,
                            EventMainRepository events, EventProductRepository products) {
        this.customers = customers;
        this.accounts = accounts;
        this.events = events;
        this.products = products;
    }

    /**
     * 최초 요청의 접수 시간과 현재 지급 자격을 검증하고 서버에서 계좌와 금액 상한을 정한다.
     * 수취계좌는 고객의 활성 계좌 중 계좌번호가 문자열 순으로 가장 앞선 값으로 고정한다.
     */
    EligiblePayout verify(PayoutClaimAttempt attempt) {
        verifyWindow(attempt.businessTime());
        EventProduct product = activeDailyProduct(attempt.productId());
        EventMain event = operatingEvent(product.getEventId(), attempt.receivedAtUtc());
        Customer customer = activeCustomer(attempt.customerNo());
        String creditAccount = accounts.findByCustomerNo(customer.getCustomerNo()).stream()
                .filter(account -> "ACTIVE".equals(account.getStatus()))
                .map(Account::getAccountNo)
                .min(String::compareTo)
                .orElseThrow(() -> new IllegalArgumentException("본인 소유의 활성 계좌가 없습니다."));
        String debitAccount = eventDebitAccount(event);
        if (debitAccount.equals(creditAccount)) {
            throw new IllegalArgumentException("출금계좌와 수취계좌는 달라야 합니다.");
        }
        if (product.getPayoutMaxAmount() <= 0) {
            throw new IllegalStateException("지급 상한금액은 0보다 커야 합니다.");
        }
        return new EligiblePayout(event.getEventId(), customer.getCustomerNo(), debitAccount,
                creditAccount, product.getPayoutMaxAmount());
    }

    /**
     * 최초 지급의 이벤트와 양쪽 계좌를 지금도 사용할 수 있는지 다시 확인한다.
     * 자격이 유효하면 기존 지급 조건을 그대로 사용한다.
     */
    void verifyRetry(EventPayout payout, LocalDateTime receivedAtUtc) {
        EventProduct product = activeDailyProduct(payout.getEventProductId());
        EventMain event = operatingEvent(product.getEventId(), receivedAtUtc);
        Customer customer = activeCustomer(payout.getCustomerNo());
        if (!payout.getEventId().equals(event.getEventId())
                || !payout.getDebitAccountNo().equals(eventDebitAccount(event))) {
            throw new IllegalArgumentException("기존 지급의 이벤트 출금계좌를 사용할 수 없습니다.");
        }
        accounts.findById(payout.getCreditAccountNo())
                .filter(account -> "ACTIVE".equals(account.getStatus())
                        && payout.getCreditAccountNo().equals(account.getAccountNo())
                        && !payout.getDebitAccountNo().equals(account.getAccountNo())
                        && customer.getCustomerNo().equals(account.getCustomerNo()))
                .orElseThrow(() -> new IllegalArgumentException("기존 수취계좌를 사용할 수 없습니다."));
    }

    /** 신규 지급과 재거래는 KST 23시 56분 전까지 접수한다. */
    static void verifyWindow(LocalDateTime businessTime) {
        if (!businessTime.toLocalTime().isBefore(CHECK_IN_CUTOFF)) {
            throw new IllegalArgumentException("일일 출석체크 접수 마감 시간입니다.");
        }
    }

    /** 서버가 지정한 상품이 활성 일일 지급 상품인지 확인한다. */
    private EventProduct activeDailyProduct(long productId) {
        return products.findById(productId)
                .filter(p -> "ACTIVE".equals(p.getProductStatus()) && "DAILY".equals(p.getPayoutCycle()))
                .orElseThrow(() -> new IllegalArgumentException("활성 일일 지급 상품이 아닙니다."));
    }

    /** 활성 이벤트의 UTC 운영 구간에서 시작은 포함하고 종료는 제외해 지급 자격을 판단한다. */
    private EventMain operatingEvent(long eventId, LocalDateTime now) {
        EventMain event = events.findById(eventId)
                .orElseThrow(() -> new IllegalArgumentException("지급 이벤트가 존재하지 않습니다."));
        if (!"ACTIVE".equals(event.getEventStatus()) || now.isBefore(event.getEventStartDatetime())
                || !now.isBefore(event.getEventEndDatetime())) {
            throw new IllegalArgumentException("지급 이벤트가 운영 중이 아닙니다.");
        }
        return event;
    }

    /** 활성 고객 원장만 신규 지급과 재거래의 지급 대상으로 인정한다. */
    private Customer activeCustomer(String customerNo) {
        return customers.findById(customerNo).filter(c -> "ACTIVE".equals(c.getStatus()))
                .orElseThrow(() -> new IllegalArgumentException("활성 고객이 아닙니다."));
    }

    /** 이벤트 설정의 출금계좌가 계좌 원장에 존재하는지 확인하고 저장된 식별자를 사용한다. */
    private String eventDebitAccount(EventMain event) {
        return accounts.findStoredAccountNo(event.getEventAccount())
                .orElseThrow(() -> new IllegalArgumentException("출금계좌가 존재하지 않습니다."));
    }

    record EligiblePayout(long eventId, String customerNo, String debitAccount, String creditAccount,
                          long maxAmount) {
    }
}
