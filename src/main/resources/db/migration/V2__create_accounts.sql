
CREATE TABLE accounts (
                          account_no VARCHAR(30) NOT NULL
                              COMMENT '계좌번호',

                          customer_no VARCHAR(20) NOT NULL
                              COMMENT '고객번호',

                          account_open_date DATE NOT NULL
                              COMMENT '계좌개설일',

                          account_type VARCHAR(20) NOT NULL
                              COMMENT '계좌구분',

                          status VARCHAR(20) NOT NULL
                              COMMENT '계좌상태',

                          balance BIGINT NOT NULL DEFAULT 0
                              COMMENT '계좌잔액',

                          created_datetime DATETIME(6) NOT NULL
                              COMMENT '최초 생성일시',

                          updated_datetime DATETIME(6) NOT NULL
                              COMMENT '최종 수정일시',

                          CONSTRAINT pk_accounts
                              PRIMARY KEY (account_no),

                          CONSTRAINT fk_accounts_customers
                              FOREIGN KEY (customer_no)
                                  REFERENCES customers (customer_no),

                          INDEX idx_accounts_01 (customer_no)

) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '계좌 기본정보 원장';
