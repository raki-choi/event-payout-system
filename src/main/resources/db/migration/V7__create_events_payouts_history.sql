CREATE TABLE events_payouts_history (
    payout_history_id BIGINT NOT NULL AUTO_INCREMENT
        COMMENT '지급이력 식별번호',

    tran_date DATE NOT NULL
        COMMENT '거래일자',

    payout_id BIGINT NOT NULL
        COMMENT '이벤트 지급원장 식별번호',

    attempt_no INT UNSIGNED NOT NULL
        COMMENT '거래시도번호',

    tran_uuid BINARY(16) NOT NULL
        COMMENT '거래 UUID',

    tran_seq INT UNSIGNED NOT NULL
        COMMENT '거래순번',

    tran_status VARCHAR(20) NOT NULL
        COMMENT '거래상태',

    error_code VARCHAR(30) NULL
        COMMENT '오류코드',

    error_message VARCHAR(255) NULL
        COMMENT '오류내용',

    customer_no VARCHAR(20) NOT NULL
        COMMENT '고객번호',

    event_product_id BIGINT NOT NULL
        COMMENT '이벤트 상품 식별번호',

    payout_period_key VARCHAR(10) NOT NULL
        COMMENT '지급기간 업무키',

    processed_by_type VARCHAR(20) NOT NULL
        COMMENT '처리 담당자',

    processed_by_id VARCHAR(64) NOT NULL
        COMMENT '처리 담당자ID',

    created_datetime DATETIME(6) NOT NULL
        COMMENT '최종생성일시',

    updated_datetime DATETIME(6) NOT NULL
        COMMENT '최종수정일시',

    CONSTRAINT pk_events_payouts_history
        PRIMARY KEY (payout_history_id),

    CONSTRAINT uk_events_payouts_history_01
        UNIQUE (tran_uuid, tran_seq),

    CONSTRAINT fk_events_payouts_history_payouts
        FOREIGN KEY (payout_id)
        REFERENCES events_payouts (payout_id),

    CONSTRAINT chk_events_payouts_history_01
        CHECK (attempt_no > 0),

    CONSTRAINT chk_events_payouts_history_02
        CHECK (tran_seq > 0),

    CONSTRAINT chk_events_payouts_history_03
        CHECK (tran_status IN (
            'PROCESSING', 'COMPLETED', 'FAILED', 'REVIEW_REQUIRED'
        )),

    CONSTRAINT chk_events_payouts_history_04
        CHECK (processed_by_type IN ('CUSTOMER', 'SYSTEM', 'OPERATOR')),

    INDEX idx_events_payouts_history_01 (tran_date, tran_status),
    INDEX idx_events_payouts_history_02 (payout_id, attempt_no)
)
ENGINE = InnoDB
DEFAULT CHARSET = utf8mb4
COLLATE = utf8mb4_0900_ai_ci
COMMENT = '이벤트 당첨금 지급 시도 및 상태 이력 (INSERT 전용)';
