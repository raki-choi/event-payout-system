package com.portfolio.payout.event.service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

final class PayoutClaimAttempt {

    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Seoul");

    private final String customerNo;
    private final long productId;
    private final LocalDateTime businessTime;
    private final LocalDateTime receivedAtUtc;
    private final PayoutClaimWrite write = new PayoutClaimWrite();

    /** 한 번 받은 서버 시각을 접수 규칙에 쓰는 KST와 원장 기록에 쓰는 마이크로초 정밀도의 UTC로 변환한다. */
    PayoutClaimAttempt(String customerNo, long productId, Instant receivedAt) {
        this.customerNo = customerNo;
        this.productId = productId;
        this.businessTime = LocalDateTime.ofInstant(receivedAt, BUSINESS_ZONE);
        this.receivedAtUtc = LocalDateTime.ofInstant(
                receivedAt.truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
    }

    /** 최초 시도번호 1과 후보 UUID를 첫 쓰기 전에 기록해 선점 트랜잭션 종료를 관찰한다. */
    void observeFirstWrite(UUID uuid) {
        write.observeFirstWrite(uuid, 1);
    }

    /** 마스터와 최초 이력이 모두 flush된 시점을 표시해 그 이후 오류를 보수적으로 판정할 수 있게 한다. */
    void markWritesFlushed() {
        write.markWritesFlushed();
    }

    /** 두 선점 쓰기의 flush를 모두 마치기 전에 전체 롤백이 확인됐는지 알려 준다. */
    boolean rolledBackBeforeCommit() {
        return write.rolledBackBeforeCommit();
    }

    /** 최초 지급 업무키와 소유권 검증에 쓰는 요청 고객 번호다. */
    String customerNo() { return customerNo; }
    /** 서버 설정에서 선택한 일일 지급 상품의 식별자다. */
    long productId() { return productId; }
    /** KST 접수 마감과 최초 업무일 계산에 사용하는 접수 시각이다. */
    LocalDateTime businessTime() { return businessTime; }
    /** 이벤트 운영 시간 비교와 지급 원장 기록에 사용하는 UTC 접수 시각이다. */
    LocalDateTime receivedAtUtc() { return receivedAtUtc; }
    /** 최초 접수의 KST 날짜를 일일 지급의 멱등키 구성 값으로 사용한다. */
    String periodKey() { return businessTime.toLocalDate().toString(); }
    /** 최초 쓰기를 시도한 UUID다. 선점 복구 조회에서 저장된 시도와 대조한다. */
    UUID candidateUuid() { return write.candidateUuid(); }
}
