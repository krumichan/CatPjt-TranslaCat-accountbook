-- ユーザーの参照元を Core に残したまま、ガケイボの書き込みと削除を同じ行で直列化する。
CREATE TABLE account_book_identity_guard (
    user_id BIGINT PRIMARY KEY
);

CREATE TABLE account_book_deletion_operation (
    user_id BIGINT PRIMARY KEY,
    operation_id CHAR(36) NOT NULL UNIQUE,
    request_fingerprint CHAR(64) NOT NULL,
    completed_at_utc VARCHAR(40),
    CONSTRAINT fk_account_book_deletion_guard FOREIGN KEY (user_id) REFERENCES account_book_identity_guard(user_id)
);

-- 引き継ぎ先のいない帳簿は、外部モデル処理が終了するまで閉鎖状態を保持する。
CREATE TABLE account_book_closure (
    account_book_id BIGINT PRIMARY KEY,
    operation_id CHAR(36) NOT NULL,
    CONSTRAINT fk_account_book_closure_book FOREIGN KEY (account_book_id) REFERENCES account_book(id) ON DELETE CASCADE
);
