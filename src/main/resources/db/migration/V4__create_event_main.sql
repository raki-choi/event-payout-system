
CREATE TABLE event_main (
                            event_id BIGINT NOT NULL AUTO_INCREMENT COMMENT '이벤트 식별번호',
                            event_dept_code VARCHAR(30) NOT NULL COMMENT '이벤트 담당 부서코드',
                            event_type VARCHAR(20) NOT NULL COMMENT '이벤트 유형',
                            event_year SMALLINT UNSIGNED NOT NULL COMMENT '이벤트 업무연도',
                            event_name VARCHAR(100) NOT NULL COMMENT '이벤트명',
                            event_status VARCHAR(20) NOT NULL COMMENT '이벤트 운영 상태',
                            event_start_datetime DATETIME(6) NOT NULL COMMENT '이벤트 시작일시',
                            event_end_datetime DATETIME(6) NOT NULL COMMENT '이벤트 종료일시',
                            event_account VARCHAR(30) NOT NULL COMMENT '이벤트 당첨금 출금계좌',
                            event_amount BIGINT NOT NULL COMMENT '이벤트 전체 지급예산',
                            created_datetime DATETIME(6) NOT NULL COMMENT '최초 생성일시',
                            updated_datetime DATETIME(6) NOT NULL COMMENT '최종 수정일시',

                            CONSTRAINT pk_event_main PRIMARY KEY (event_id),
                            CONSTRAINT fk_event_main_accounts
                                FOREIGN KEY (event_account) REFERENCES accounts (account_no),
                            CONSTRAINT chk_event_main_01 CHECK (event_amount >= 0),
                            CONSTRAINT chk_event_main_02 CHECK (event_start_datetime <= event_end_datetime),
                            CONSTRAINT chk_event_main_03 CHECK (event_status IN ('READY', 'ACTIVE', 'PAUSED', 'CLOSED')),

                            INDEX idx_event_main_01 (event_dept_code, event_type, event_year, event_status),
                            INDEX idx_event_main_02 (event_account)
)
    ENGINE = InnoDB
DEFAULT CHARSET = utf8mb4
COLLATE = utf8mb4_0900_ai_ci
COMMENT = '이벤트 마스터 원장';
