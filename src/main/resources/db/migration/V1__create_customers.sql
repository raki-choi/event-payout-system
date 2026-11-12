
CREATE TABLE customers (
                           customer_no VARCHAR(20) NOT NULL
                               COMMENT '고객번호',

                           join_date DATE NOT NULL
                                COMMENT '가입일',

                           status VARCHAR(20) NOT NULL
                               COMMENT '고객상태',

                           created_datetime DATETIME(6) NOT NULL
                                COMMENT '최초 등록일시',

                           updated_datetime DATETIME(6) NOT NULL
                                COMMENT '최종 수정일시',

                           CONSTRAINT pk_customers
                               PRIMARY KEY (customer_no),

                           INDEX idx_customers_01 (
                                join_date,
                                status
                            ),
                           CONSTRAINT chk_customers_status
                               CHECK (
                                   status IN (
                                              'ACTIVE',
                                              'SUSPENDED',
                                              'CLOSED'
                                       )
                                   )
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COMMENT = '고객 기본정보 원장';
