package jp.co.translacat.domain.accountbook.analysis.service;

import java.time.LocalDate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 分析結果と同じトランザクション内で Core 向け通知の送信予定を記録する。 */
@Service
public class SpendingAnalysisNotifications {
    private final JdbcTemplate jdbc;

    /** ガケイボのデータソースを使用する。 */
    public SpendingAnalysisNotifications(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 同じジョブの完了を再処理しても通知を重複登録しない。 */
    public void notifySpendingAnalysisCompleted(Long userId, Long bookId, Long jobId,
            LocalDate start, LocalDate endExclusive) {
        jdbc.update("""
                INSERT INTO account_book_analysis_notification
                    (job_id, user_id, account_book_id, period_start, period_end_exclusive)
                VALUES (?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE job_id = job_id
                """, jobId, userId, bookId, start, endExclusive);
    }
}
