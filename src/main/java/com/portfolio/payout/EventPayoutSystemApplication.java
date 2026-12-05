package com.portfolio.payout;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.TimeZone;

@SpringBootApplication
public class EventPayoutSystemApplication {

	/** Spring을 초기화하기 전에 JVM 기본 시간대를 UTC로 맞춰 처리 시각의 기준을 통일한다. */
	public static void main(String[] args) {
		TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
		SpringApplication.run(EventPayoutSystemApplication.class, args);
	}

}
