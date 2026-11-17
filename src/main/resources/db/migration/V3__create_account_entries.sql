
CREATE TABLE account_entries (
                                 entry_id BIGINT NOT NULL AUTO_INCREMENT
        COMMENT '거래내역 고유번호',

                                 account_no VARCHAR(30) NOT NULL
                                     COMMENT '계좌번호',

                                 tran_date DATE NOT NULL
                                     COMMENT '금융거래 업무일자',

                                 tran_seq INT UNSIGNED NOT NULL
        COMMENT '계좌별 거래일자별 순번',

                                 tran_type VARCHAR(10) NOT NULL
                                     COMMENT '거래종류',

                                 tran_amount BIGINT NOT NULL
                                     COMMENT '거래금액',

                                 customer_no VARCHAR(20) NOT NULL
                                     COMMENT '고객번호',

                                 tran_uuid BINARY(16) NOT NULL
        COMMENT '금융거래 식별번호',

                                 created_datetime DATETIME(6) NOT NULL
        COMMENT '거래내역 생성일시',

                                 updated_datetime DATETIME(6) NOT NULL
        COMMENT '거래내역 수정일시',

                                 CONSTRAINT pk_account_entries
                                     PRIMARY KEY (entry_id),

                                 UNIQUE INDEX idx_account_entries_01 (
                                     account_no,
                                     tran_date,
                                     tran_seq
                                     ),

                                 INDEX idx_account_entries_02 (
        customer_no,
        tran_date,
        account_no
    ),

                                 INDEX idx_account_entries_03 (
        tran_uuid
    ),

                                 CONSTRAINT fk_account_entries_accounts
                                     FOREIGN KEY (account_no)
                                         REFERENCES accounts (account_no)

) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COMMENT = '수신 입출금 거래내역 원장';
