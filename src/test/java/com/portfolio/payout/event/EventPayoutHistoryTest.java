package com.portfolio.payout.event;

import com.portfolio.payout.event.domain.EventPayout;
import com.portfolio.payout.event.domain.EventPayoutHistory;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * DB 없이 이력 팩토리의 마스터 스냅샷 복사와 도메인 입력 제약을 확인한다. DB CHECK와 영속성은 Repository 통합 테스트의 범위다.
 */
class EventPayoutHistoryTest {

    private EventPayout payout() {
        LocalDateTime now = LocalDateTime.now(Clock.systemUTC());
        EventPayout payout = new EventPayout(
                10L, 100L, "CUSTOMER01", "ONCE",
                "FUND01", "RECV01", UUID.randomUUID(),
                LocalDate.now(Clock.systemUTC()), 10_000L, now);
        // JPA가 생성해주는 PK를 단위 테스트에서만 흉내낸다.
        ReflectionTestUtils.setField(payout, "payoutId", 1000L);
        return payout;
    }

    private EventPayoutHistory history(EventPayout payout, int attemptNo, int tranSeq) {
        return EventPayoutHistory.fromPayout(
                payout, attemptNo, tranSeq, "PROCESSING", null, null,
                "CUSTOMER", "CUSTOMER01", LocalDateTime.now(Clock.systemUTC()));
    }

    /**
     * <p><strong>목적</strong> 최초 이력이 현재 마스터의 업무 식별값을 이어받는지 검증한다.</p>
     * <p><strong>검증 배경</strong> 마스터 상태가 이후 바뀌어도 이력이 어느 지급 시도에 해당하는지 추적할 수 있어야 한다.</p>
     * <p><strong>사전 조건</strong> ID가 지정된 마스터에서 시도번호 1, 순번 1의 PROCESSING 이력을 생성한다.</p>
     * <p><strong>기대 결과</strong> 지급 ID·UUID·업무키·거래일, 상태와 순번이 일치하고 최초 생성·수정 시각이 같다.</p>
     * <p><strong>정합성 위험</strong> 이력과 마스터가 서로 다른 거래를 가리켜 장애 후 대사 근거가 약해질 수 있다.</p>
     */
    @Test
    void copiesCurrentPayoutSnapshot() {
        EventPayout payout = payout();
        EventPayoutHistory history = history(payout, 1, 1);

        assertEquals(payout.getPayoutId(), history.getPayoutId());
        assertEquals(payout.getTranUuid(), history.getTranUuid());
        assertEquals(payout.getTranDate(), history.getTranDate());
        assertEquals(payout.getCustomerNo(), history.getCustomerNo());
        assertEquals(payout.getEventProductId(), history.getEventProductId());
        assertEquals(payout.getPayoutPeriodKey(), history.getPayoutPeriodKey());
        assertEquals(1, history.getAttemptNo());
        assertEquals(1, history.getTranSeq());
        assertEquals("PROCESSING", history.getTranStatus());
        assertEquals(history.getCreatedDatetime(), history.getUpdatedDatetime());
    }

    /**
     * <p><strong>목적</strong> 지급 마스터 ID가 없는 상태에서 이력을 만들 수 없는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 이력은 반드시 지급 원장의 부모 행을 식별할 수 있어야 한다.</p>
     * <p><strong>사전 조건</strong> 저장하지 않은 EventPayout 객체로 최초 PROCESSING 이력을 생성한다.</p>
     * <p><strong>기대 결과</strong> 팩토리가 IllegalArgumentException으로 거절한다.</p>
     * <p><strong>정합성 위험</strong> 부모 ID가 빠진 이력이 작성되면 시도 기록을 원장과 연결할 수 없다.</p>
     */
    @Test
    void rejectsUnsavedPayout() {
        EventPayout unsaved = new EventPayout(
                10L, 100L, "CUSTOMER01", "ONCE",
                "FUND01", "RECV01", UUID.randomUUID(),
                LocalDate.now(Clock.systemUTC()), 10_000L,
                LocalDateTime.now(Clock.systemUTC()));
        assertThrows(IllegalArgumentException.class,
                () -> history(unsaved, 1, 1));
    }

    /**
     * <p><strong>목적</strong> 0인 시도번호 또는 상태 순번이 도메인에서 거절되는지 검증한다.</p>
     * <p><strong>검증 배경</strong> 최초 시도와 UUID별 이력 순번은 1부터 시작한다.</p>
     * <p><strong>사전 조건</strong> ID가 있는 마스터에 시도번호만 0인 경우와 순번만 0인 경우를 각각 적용한다.</p>
     * <p><strong>기대 결과</strong> 두 호출 모두 IllegalArgumentException을 던진다.</p>
     * <p><strong>정합성 위험</strong> 잘못된 번호가 허용되면 최초 상태와 후속 상태의 경계가 모호해질 수 있다.</p>
     */
    @Test
    void rejectsNonPositiveAttemptAndSequence() {
        EventPayout payout = payout();
        assertThrows(IllegalArgumentException.class, () -> history(payout, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> history(payout, 1, 0));
    }

    /**
     * <p><strong>목적</strong> 이력 팩토리가 허용되지 않은 상태와 처리자 유형을 거절하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 장애 복구와 감사에서 상태와 처리 주체를 구별할 수 있어야 한다.</p>
     * <p><strong>사전 조건</strong> 상태 UNKNOWN과 처리자 유형 ROBOT을 각각 전달한다.</p>
     * <p><strong>기대 결과</strong> 두 입력 모두 IllegalArgumentException으로 거절된다.</p>
     * <p><strong>정합성 위험</strong> 해석할 수 없는 상태나 담당 유형이 이력에 들어갈 수 있다.</p>
     */
    @Test
    void rejectsInvalidStatusAndProcessorType() {
        EventPayout payout = payout();
        LocalDateTime now = LocalDateTime.now(Clock.systemUTC());
        assertThrows(IllegalArgumentException.class, () ->
                EventPayoutHistory.fromPayout(payout, 1, 1, "UNKNOWN", null, null,
                        "CUSTOMER", "CUSTOMER01", now));
        assertThrows(IllegalArgumentException.class, () ->
                EventPayoutHistory.fromPayout(payout, 1, 1, "PROCESSING", null, null,
                        "ROBOT", "SERVICE01", now));
    }

    /**
     * <p><strong>목적</strong> 공백으로 구성된 처리자 ID가 거절되는지 검증한다.</p>
     * <p><strong>검증 배경</strong> 감사 기록에는 상태를 기록한 고객 또는 시스템의 식별 근거가 필요하다.</p>
     * <p><strong>사전 조건</strong> 처리자 유형은 CUSTOMER로 지정하고 ID는 공백으로만 전달한다.</p>
     * <p><strong>기대 결과</strong> 이력 팩토리가 IllegalArgumentException을 던진다.</p>
     * <p><strong>정합성 위험</strong> 처리 주체를 추적할 수 없는 이력이 만들어질 수 있다.</p>
     */
    @Test
    void rejectsBlankProcessorId() {
        assertThrows(IllegalArgumentException.class, () ->
                EventPayoutHistory.fromPayout(payout(), 1, 1, "PROCESSING",
                        null, null, "CUSTOMER", "  ",
                        LocalDateTime.now(Clock.systemUTC())));
    }
}
