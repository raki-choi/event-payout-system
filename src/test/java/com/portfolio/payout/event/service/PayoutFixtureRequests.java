package com.portfolio.payout.event.service;

import java.time.Clock;
import org.springframework.context.ApplicationContext;

/** 각 시험의 상품 ID를 사용하는 고객 진입점에도 Spring 트랜잭션 어드바이스를 적용한다. */
final class PayoutFixtureRequests {

    private PayoutFixtureRequests() {}

    static EventPayoutService forProduct(ApplicationContext context, long productId) {
        var service = new EventPayoutService(context.getBean(PayoutClaimService.class),
                context.getBean(PayoutRetryClaimService.class), context.getBean(PayoutExecutionService.class),
                context.getBean(PayoutFailureService.class), context.getBean(PayoutReconciliationService.class),
                context.getBean(Clock.class), productId);
        return (EventPayoutService) context.getAutowireCapableBeanFactory()
                .initializeBean(service, "payoutFixtureRequests");
    }
}
