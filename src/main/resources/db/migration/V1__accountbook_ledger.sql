-- Core のアカウント ID を保存する。Core DB への外部キーは作らない。
CREATE TABLE currency (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    code VARCHAR(10) NOT NULL UNIQUE,
    name VARCHAR(100) NOT NULL,
    symbol VARCHAR(10),
    decimal_places INT NOT NULL,
    enabled BOOLEAN NOT NULL,
    base_currency BOOLEAN NOT NULL,
    created_by VARCHAR(50), created_at DATETIME(6) NOT NULL,
    updated_by VARCHAR(50), updated_at DATETIME(6) NOT NULL
);

CREATE TABLE account_book (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    currency_id BIGINT NOT NULL,
    name VARCHAR(100) NOT NULL,
    category VARCHAR(50) NOT NULL,
    description VARCHAR(1000),
    capacity INT NOT NULL,
    deleted BOOLEAN,
    deleted_at DATETIME(6),
    created_by VARCHAR(50), created_at DATETIME(6) NOT NULL,
    updated_by VARCHAR(50), updated_at DATETIME(6) NOT NULL,
    CONSTRAINT fk_book_currency FOREIGN KEY (currency_id) REFERENCES currency(id),
    INDEX idx_book_owner (user_id)
);

CREATE TABLE account_book_member (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    account_book_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    role VARCHAR(20) NOT NULL,
    deleted BOOLEAN NOT NULL,
    created_by VARCHAR(50), created_at DATETIME(6) NOT NULL,
    updated_by VARCHAR(50), updated_at DATETIME(6) NOT NULL,
    CONSTRAINT fk_member_book FOREIGN KEY (account_book_id) REFERENCES account_book(id),
    CONSTRAINT uk_account_book_member_account_book_user UNIQUE (account_book_id, user_id),
    INDEX idx_book_member_user (user_id, deleted)
);

CREATE TABLE account_book_invitation (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    account_book_id BIGINT NOT NULL,
    inviter_user_id BIGINT NOT NULL,
    invitee_user_id BIGINT NOT NULL,
    role VARCHAR(20) NOT NULL,
    status VARCHAR(20) NOT NULL,
    responded_at DATETIME(6),
    created_by VARCHAR(50), created_at DATETIME(6) NOT NULL,
    updated_by VARCHAR(50), updated_at DATETIME(6) NOT NULL,
    CONSTRAINT fk_invitation_book FOREIGN KEY (account_book_id) REFERENCES account_book(id),
    INDEX idx_account_book_invitation_invitee_status (invitee_user_id, status),
    INDEX idx_account_book_invitation_account_book_status (account_book_id, status),
    INDEX idx_account_book_invitation_inviter (inviter_user_id)
);

CREATE TABLE account_book_category (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    account_book_id BIGINT NOT NULL,
    name VARCHAR(100) NOT NULL,
    display_order INT NOT NULL,
    active BOOLEAN NOT NULL,
    CONSTRAINT fk_category_book FOREIGN KEY (account_book_id) REFERENCES account_book(id),
    CONSTRAINT uk_account_book_category_account_book_id_name UNIQUE (account_book_id, name)
);

CREATE TABLE account_book_fixed_cost (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    account_book_id BIGINT NOT NULL,
    title VARCHAR(100) NOT NULL,
    store_name VARCHAR(100),
    category VARCHAR(100) NOT NULL,
    amount DECIMAL(28,8) NOT NULL,
    payment_day INT NOT NULL,
    start_month DATE NOT NULL,
    end_month DATE,
    last_generated_month DATE,
    memo VARCHAR(500),
    active BOOLEAN NOT NULL,
    deleted BOOLEAN NOT NULL,
    deleted_at DATETIME(6),
    CONSTRAINT fk_fixed_cost_book FOREIGN KEY (account_book_id) REFERENCES account_book(id)
);

CREATE TABLE account_book_monthly_goals (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    account_book_id BIGINT NOT NULL,
    target_year INT NOT NULL,
    target_month INT NOT NULL,
    goal_amount DECIMAL(28,8) NOT NULL,
    created_by VARCHAR(50), created_at DATETIME(6) NOT NULL,
    updated_by VARCHAR(50), updated_at DATETIME(6) NOT NULL,
    CONSTRAINT fk_goal_book FOREIGN KEY (account_book_id) REFERENCES account_book(id),
    CONSTRAINT uk_account_book_monthly_goal UNIQUE (account_book_id, target_year, target_month)
);

-- 丸める前の原通貨金額と、適用したレート・ポリシーの証跡も復元する。
CREATE TABLE account_book_transactions (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    account_book_id BIGINT NOT NULL,
    type VARCHAR(20) NOT NULL,
    amount DECIMAL(28,8) NOT NULL,
    original_amount DECIMAL(28,8),
    original_currency_code VARCHAR(3),
    exchange_rate DECIMAL(38,18),
    requested_rate_date DATE,
    effective_rate_date DATE,
    exchange_rate_provider VARCHAR(50),
    target_currency_code VARCHAR(3),
    rate_fetched_at DATETIME(6),
    converted_at DATETIME(6),
    rounding_precision INT,
    rounding_mode VARCHAR(20),
    conversion_policy_version VARCHAR(40),
    conversion_quote_id VARCHAR(64),
    purchase_total DECIMAL(28,8),
    book_amount DECIMAL(28,8),
    receipt_payment_breakdown_json TEXT,
    cash_tendered DECIMAL(28,8),
    change_amount DECIMAL(28,8),
    amount_policy_version VARCHAR(40),
    amount_reason VARCHAR(100),
    amount_review_status VARCHAR(20),
    receipt_branch_name VARCHAR(100),
    merchant_key VARCHAR(120),
    receipt_source_image_id VARCHAR(100),
    receipt_analysis_revision INT,
    receipt_transaction_time VARCHAR(8),
    title VARCHAR(100) NOT NULL,
    store_name VARCHAR(100),
    category VARCHAR(50) NOT NULL,
    transaction_date DATE NOT NULL,
    source_type VARCHAR(30),
    source_id BIGINT,
    source_year INT,
    source_month INT,
    memo VARCHAR(500),
    created_by VARCHAR(50), created_at DATETIME(6) NOT NULL,
    updated_by VARCHAR(50), updated_at DATETIME(6) NOT NULL,
    CONSTRAINT fk_transaction_book FOREIGN KEY (account_book_id) REFERENCES account_book(id),
    CONSTRAINT uk_account_book_transaction_source UNIQUE
        (account_book_id, source_type, source_id, source_year, source_month),
    INDEX ix_account_book_transactions_merchant_key (account_book_id, merchant_key),
    INDEX ix_account_book_transactions_date (account_book_id, transaction_date, id)
);

-- Idempotency キー、要求の指紋、確定したレスポンスを同じトランザクションで保存する。
CREATE TABLE receipt_batch_registration (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    account_book_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    idempotency_key VARCHAR(100) NOT NULL,
    payload_fingerprint VARCHAR(64) NOT NULL,
    response_json LONGTEXT,
    created_by VARCHAR(50), created_at DATETIME(6) NOT NULL,
    CONSTRAINT uk_receipt_batch_idempotency UNIQUE (account_book_id, user_id, idempotency_key)
);

CREATE TABLE exchange_rate (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    source_currency_code VARCHAR(3) NOT NULL,
    target_currency_code VARCHAR(3) NOT NULL,
    rate DECIMAL(38,18) NOT NULL,
    requested_rate_date DATE NOT NULL,
    rate_date DATE NOT NULL,
    provider VARCHAR(50) NOT NULL,
    rate_fetched_at DATETIME(6),
    created_by VARCHAR(50), created_at DATETIME(6) NOT NULL,
    updated_by VARCHAR(50), updated_at DATETIME(6) NOT NULL,
    CONSTRAINT uk_exchange_rate_daily UNIQUE (source_currency_code, target_currency_code, requested_rate_date, provider)
);

CREATE TABLE receipt_keyword (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    currency_code VARCHAR(10),
    ocr_language VARCHAR(30) NOT NULL,
    keyword_type VARCHAR(30) NOT NULL,
    keyword VARCHAR(100) NOT NULL,
    enabled BOOLEAN NOT NULL,
    display_order INT NOT NULL,
    deleted BOOLEAN NOT NULL,
    created_by VARCHAR(50), created_at DATETIME(6) NOT NULL,
    updated_by VARCHAR(50), updated_at DATETIME(6) NOT NULL,
    INDEX idx_receipt_keyword_lookup (currency_code, ocr_language, keyword_type, enabled, deleted)
);

CREATE TABLE receipt_ocr_setting (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    currency_code VARCHAR(10) NOT NULL UNIQUE,
    ocr_language VARCHAR(30) NOT NULL,
    enabled BOOLEAN NOT NULL,
    deleted BOOLEAN NOT NULL,
    created_by VARCHAR(50), created_at DATETIME(6) NOT NULL,
    updated_by VARCHAR(50), updated_at DATETIME(6) NOT NULL
);
