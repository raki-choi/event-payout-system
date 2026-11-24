package com.portfolio.payout.event;

import com.portfolio.payout.event.domain.EventPayout;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * EventPayout 객체의 최초 상태와 생성 시 업무 제약을 검증하는 단위 테스트다. DB 제약이나 실제 상태 전이는 실행하지 않는다.
 */
class EventPayoutTest {
    private final UUID uuid = UUID.randomUUID();
    private final LocalDate tranDate = LocalDate.of(2026, 11, 22);
    private final LocalDateTime now = LocalDateTime.of(2026, 11, 22, 9, 0);

    private EventPayout create(long amount, String from, String to) {
        return new EventPayout(
                1L, 10L, "CUS001", "ONCE", from, to,
                uuid, tranDate, amount, now
        );
    }

    /**
     * <p><strong>목적</strong> 정상 마스터 객체가 지급 완료가 아닌 선점 상태로 생성되는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 실제 송금 이전의 상태와 완료 상태를 분리해야 지급을 조기에 확정하지 않는다.</p>
     * <p><strong>사전 조건</strong> 서로 다른 계좌, 지정 UUID와 시작 시각, 50,000원을 사용해 객체를 생성한다.</p>
     * <p><strong>기대 결과</strong> PROCESSING 상태, 지정 UUID·금액·시작 시각이 보존되고 완료 시각은 비어 있다.</p>
     * <p><strong>정합성 위험</strong> 신규 지급이 완료로 오인되거나 시도 식별과 금액이 달라질 수 있다.</p>
     */
    @Test
    void initialStateIsProcessing() {
        EventPayout payout = create(50_000L, "FUND001", "RECV001");

        assertEquals("PROCESSING", payout.getPayoutStatus());
        assertEquals(uuid, payout.getTranUuid());
        assertEquals(50_000L, payout.getPayoutAmount());
        assertEquals(now, payout.getProcessingStartedDatetime());
        assertNull(payout.getCompletedDatetime());
    }

    /**
     * <p><strong>목적</strong> 0원과 음수 금액으로 지급 마스터를 생성할 수 없는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 확정 지급액은 양수여야 후속 계좌 변동의 의미가 유지된다.</p>
     * <p><strong>사전 조건</strong> 유효한 양쪽 계좌에 금액 0과 -100을 각각 전달한다.</p>
     * <p><strong>기대 결과</strong> 두 입력 모두 IllegalArgumentException으로 거절된다.</p>
     * <p><strong>정합성 위험</strong> 0원 지급이나 방향이 뒤집힌 금액이 금융거래 후보가 될 수 있다.</p>
     */
    @Test
    void rejectNonPositiveAmount() {
        assertThrows(IllegalArgumentException.class,
                () -> create(0, "FUND001", "RECV001"));
        assertThrows(IllegalArgumentException.class,
                () -> create(-100, "FUND001", "RECV001"));
    }

    /**
     * <p><strong>목적</strong> 같은 문자열의 출금·수취계좌를 도메인 생성자가 차단하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 자기 계좌로의 이체를 지급으로 기록하면 실제 자금 이동과 상태가 어긋날 수 있다.</p>
     * <p><strong>사전 조건</strong> 양쪽에 SAME001을 지정해 지급 객체를 생성한다.</p>
     * <p><strong>기대 결과</strong> IllegalArgumentException이 발생한다.</p>
     * <p><strong>정합성 위험</strong> 잔액 순변동 없이 지급이 성립한 것으로 오인될 수 있다. DB collation 동등 비교는 별도 TX1 테스트
     * 범위다.</p>
     */
    @Test
    void rejectSameDebitAndCreditAccount() {
        assertThrows(IllegalArgumentException.class,
                () -> create(50_000, "SAME001", "SAME001"));
    }

    /**
     * <p><strong>목적</strong> 공백 지급기간으로 업무키를 구성할 수 없는지 검증한다.</p>
     * <p><strong>검증 배경</strong> 고객·상품별 지급 건의 멱등성에는 의미 있는 기간 식별자가 필요하다.</p>
     * <p><strong>사전 조건</strong> 다른 입력은 유효하게 두고 지급기간 키에 공백을 전달한다.</p>
     * <p><strong>기대 결과</strong> 지급 마스터 생성이 IllegalArgumentException으로 거절된다.</p>
     * <p><strong>정합성 위험</strong> 서로 다른 업무일의 지급이 빈 기간 키에 혼재하거나 반복될 수 있다.</p>
     */
    @Test
    void rejectEmptyPeriodKey() {
        assertThrows(IllegalArgumentException.class,
                () -> new EventPayout(1L, 10L, "CUS001", " ",
                        "FUND001", "RECV001", uuid, tranDate, 50_000L, now));
    }
}
