CREATE TABLE event_products (
                                event_product_id BIGINT NOT NULL AUTO_INCREMENT
                                    COMMENT '이벤트 상품 식별번호',

                                event_id BIGINT NOT NULL
                                    COMMENT '이벤트 식별번호',

                                product_code VARCHAR(30) NOT NULL
                                    COMMENT '이벤트 상품 업무코드',

                                product_name VARCHAR(100) NOT NULL
                                    COMMENT '이벤트 상품명',

                                product_status VARCHAR(20) NOT NULL
                                    COMMENT '이벤트 상품 운영상태',

                                payout_cycle VARCHAR(20) NOT NULL
                                    COMMENT '상품 지급주기',

                                payout_max_amount BIGINT NOT NULL
                                    COMMENT '상품별 1회 지급금액 상한',

                                created_datetime DATETIME(6) NOT NULL
                                    COMMENT '최초 생성일시',

                                updated_datetime DATETIME(6) NOT NULL
                                    COMMENT '최종 수정일시',

                                CONSTRAINT pk_event_products
                                    PRIMARY KEY (event_product_id),

                                CONSTRAINT fk_event_products_main
                                    FOREIGN KEY (event_id)
                                        REFERENCES event_main (event_id),

                                CONSTRAINT uk_event_products_01
                                    UNIQUE (event_id, product_code),

                                CONSTRAINT uk_event_products_02
                                    UNIQUE (event_id, event_product_id),

                                CONSTRAINT chk_event_products_01
                                    CHECK (payout_max_amount > 0),

                                CONSTRAINT chk_event_products_02
                                    CHECK (payout_cycle IN ('ONCE', 'MONTHLY', 'DAILY')),

                                CONSTRAINT chk_event_products_03
                                    CHECK (product_status IN ('ACTIVE', 'INACTIVE'))

) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '이벤트 상품정보';