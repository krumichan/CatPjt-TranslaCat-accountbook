-- 照合本文や行単位のダイジェストを保持しない。期限内の操作と比較結果だけを保存する。
-- 帳簿と操作に外部キーを持たせない。比較の認可は受付前にも登録され、帳簿は完了時に削除される。
CREATE TABLE account_book_replica_close_check (
    operation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    user_id BIGINT NOT NULL,
    book_id BIGINT NOT NULL,
    generation VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    ticket CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    requested_at VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    expected_tag BINARY(32) NOT NULL,
    matched BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (operation_id,book_id),
    KEY ix_account_book_replica_close_expiry (expires_at)
) ENGINE=InnoDB;
