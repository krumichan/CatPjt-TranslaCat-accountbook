-- The proof belongs to a committed deletion, and survives deletion of the referenced ledger.
CREATE TABLE account_book_archive_disposition (
    user_id BIGINT PRIMARY KEY,
    operation_id CHAR(36) NOT NULL UNIQUE,
    requested_at_utc VARCHAR(40) NOT NULL,
    decisions_json MEDIUMTEXT NOT NULL,
    CONSTRAINT fk_account_book_archive_disposition_user
        FOREIGN KEY (user_id) REFERENCES account_book_deletion_operation(user_id)
);
