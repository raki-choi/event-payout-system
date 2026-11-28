ALTER TABLE accounts
    ADD COLUMN version BIGINT NOT NULL DEFAULT 0
    COMMENT 'JPA optimistic locking version';
