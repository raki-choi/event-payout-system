CREATE TABLE events_payouts (
    payout_id BIGINT NOT NULL AUTO_INCREMENT
        COMMENT '지급원장 식별번호',

    event_id BIGINT NOT NULL
        COMMENT '이벤트 식별번호',

    event_product_id BIGINT NOT NULL
        COMMENT '이벤트 상품 식별번호',

    customer_no VARCHAR(20) NOT NULL
        COMMENT '지급 대상 고객번호',

    payout_period_key VARCHAR(10) NOT NULL
        COMMENT '지급기간 식별키: ONCE / YYYY-MM / YYYY-MM-DD',

    debit_account_no VARCHAR(30) NOT NULL
        COMMENT '당첨금 출금계좌번호',

    credit_account_no VARCHAR(30) NOT NULL
        COMMENT '당첨금 입금계좌번호',

    tran_uuid BINARY(16) NOT NULL
        COMMENT '현재 금융거래 시도 UUID',

    tran_date DATE NOT NULL
        COMMENT '현재 금융거래 업무일자',

    payout_amount BIGINT NOT NULL
        COMMENT '확정 지급금액',

    payout_status VARCHAR(20) NOT NULL
        COMMENT 'PROCESSING/COMPLETED/FAILED/REVIEW_REQUIRED',

    processing_started_datetime DATETIME(6) NOT NULL
        COMMENT '현재 지급 실행 시도 시작일시',

    completed_datetime DATETIME(6) NULL
        COMMENT '지급 성공 확정일시',

    created_datetime DATETIME(6) NOT NULL
        COMMENT '지급원장 최초 생성일시',

    updated_datetime DATETIME(6) NOT NULL
        COMMENT '지급원장 최종 수정일시',

    CONSTRAINT pk_events_payouts
        PRIMARY KEY (payout_id),

    CONSTRAINT uk_events_payouts_01
        UNIQUE (customer_no, event_product_id, payout_period_key),

    CONSTRAINT fk_events_payouts_products
        FOREIGN KEY (event_id, event_product_id)
        REFERENCES event_products (event_id, event_product_id),

    CONSTRAINT fk_events_payouts_customers
        FOREIGN KEY (customer_no)
        REFERENCES customers (customer_no),

    CONSTRAINT fk_events_payouts_debit_accounts
        FOREIGN KEY (debit_account_no)
        REFERENCES accounts (account_no),

    CONSTRAINT fk_events_payouts_credit_accounts
        FOREIGN KEY (credit_account_no)
        REFERENCES accounts (account_no),

    CONSTRAINT chk_events_payouts_01
        CHECK (payout_amount > 0),

    CONSTRAINT chk_events_payouts_02
        CHECK (payout_status IN (
            'PROCESSING', 'COMPLETED', 'FAILED', 'REVIEW_REQUIRED'
        )),

    INDEX idx_events_payouts_01 (event_id, event_product_id, tran_date),
    INDEX idx_events_payouts_02 (tran_date, payout_status, processing_started_datetime),
    INDEX idx_events_payouts_03 (payout_status, processing_started_datetime),
    INDEX idx_events_payouts_04 (tran_uuid)
)
ENGINE = InnoDB
DEFAULT CHARSET = utf8mb4
COLLATE = utf8mb4_0900_ai_ci
COMMENT = '이벤트 당첨금 지급원장';
