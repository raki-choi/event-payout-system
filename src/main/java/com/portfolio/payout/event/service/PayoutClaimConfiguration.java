package com.portfolio.payout.event.service;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.security.SecureRandom;
import java.time.Clock;

@Configuration(proxyBeanMethods = false)
class PayoutClaimConfiguration {

    @Bean
    Clock payoutClock() {
        return Clock.systemUTC();
    }

    @Bean
    SecureRandom payoutRandom() {
        return new SecureRandom();
    }
}
