-- 分析の確定と通知要求を同じトランザクションでコミットする。
CREATE TABLE account_book_analysis_notification (
    job_id BIGINT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    account_book_id BIGINT NOT NULL,
    period_start DATE NOT NULL,
    period_end_exclusive DATE NOT NULL,
    CONSTRAINT fk_analysis_notification_job FOREIGN KEY (job_id)
        REFERENCES account_book_spending_analysis_job(id) ON DELETE CASCADE
);
