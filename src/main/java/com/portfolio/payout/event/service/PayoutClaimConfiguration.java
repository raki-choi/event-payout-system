package com.portfolio.payout.event.service;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.security.SecureRandom;
import java.time.Clock;

@Configuration(proxyBeanMethods = false)
class PayoutClaimConfiguration {

    /** 서버가 접수·완료 시각을 읽는 공통 UTC 시계를 제공한다. */
    @Bean
    Clock payoutClock() {
        return Clock.systemUTC();
    }

    /** 신규 일일 지급 금액 추첨에 사용하는 난수 생성기를 제공한다. */
    @Bean
    SecureRandom payoutRandom() {
        return new SecureRandom();
    }
}
