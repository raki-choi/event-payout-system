package com.portfolio.payout.testsupport;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/** MySQL을 사용하는 Spring 테스트는 검증된 테스트 전용 인스턴스에서 실행한다. */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@ActiveProfiles("test")
@Import(TestMysqlConfiguration.class)
public @interface IsolatedMysqlTest {
}
