package jp.co.translacat.infrastructure.core;

import java.net.URI;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import jp.co.translacat.domain.accountbook.lifecycle.AccountBookWriteGuard;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/** コミット済みの分析完了通知を Core に伝える。 */
@Component
@ConditionalOnProperty(name = "accountbook.write-enabled", havingValue = "true")
public class AnalysisNotificationRelay {
    private static final Logger LOG = LoggerFactory.getLogger(AnalysisNotificationRelay.class);
    private final JdbcTemplate jdbc;
    private final RestClient core;
    private final AccountBookWriteGuard guard;
    private final TransactionTemplate tx;
    private final CoreCallMaintenance maintenance;

    /** メンテナンス制御を設定しない既存の直接利用では、同じジョブ ID の再送を維持する。 */
    public AnalysisNotificationRelay(JdbcTemplate jdbc, AccountBookWriteGuard guard,
            PlatformTransactionManager transactions, URI url, String apiKey) {
        this(jdbc, guard, transactions, url, apiKey, new CoreCallMaintenance("", jdbc));
    }

    /** Core の冪等通知エンドポイントと、通知開始を止めるローカル境界を設定する。 */
    @Autowired
    public AnalysisNotificationRelay(JdbcTemplate jdbc, AccountBookWriteGuard guard,
            PlatformTransactionManager transactions, @Value("${accountbook.core.url}") URI url,
            @Value("${accountbook.core.api-key}") String apiKey, CoreCallMaintenance maintenance) {
        this.maintenance = maintenance;
        this.jdbc = jdbc;
        this.guard = guard;
        this.tx = new TransactionTemplate(transactions);
        // 各通知を独立した取引にし、呼び出し側に取引があっても実コミットまで待つ。
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        var timeout = new SimpleClientHttpRequestFactory();
        timeout.setConnectTimeout(Duration.ofSeconds(2));
        timeout.setReadTimeout(Duration.ofSeconds(3));
        core = RestClient.builder().baseUrl(url.toString())
                .requestFactory(timeout).defaultHeader("X-API-KEY", apiKey).build();
    }

    /** 新規通知は一件ずつ受け付け、応答と DB コミットを待って受付枠を解放する。 */
    @Scheduled(fixedDelayString = "${accountbook.notification-delay-ms:5000}")
    public void deliver() {
        if (!maintenance.canPoll()) {
            return;
        }

        // 上限を設定し、Core が停止しているときは次回まで外部呼び出しを控える。
        var pending = jdbc.query("""
                SELECT job_id, user_id, account_book_id, period_start, period_end_exclusive
                FROM account_book_analysis_notification
                ORDER BY job_id LIMIT 20
                """, (row, number) -> notification(row));
        for (var item : pending) {
            // 停止を同じバッチの後続行にも適用し、許可済みの一件だけをコミットまで通す。
            try (var admitted = maintenance.admitNotification()) {
                if (admitted == null) {
                    return;
                }
                tx.executeWithoutResult(ignored -> deliverLocked(item, admitted));
                admitted.committed();
            } catch (AccountBookWriteGuard.Rejected blocked) {
                // 削除処理が未送信の通知を削除する。ここから Core へ送信しない。
                continue;
            } catch (RestClientException error) {
                LOG.warn("Accountbook analysis notification remains pending");
                return;
            }
        }
    }

    // Core が通知を受領するまでアカウントと帳簿を確保し、同時削除と順序を合わせる。
    // 対象の利用者と帳簿を確認し、まだ待機中の完了通知だけを Core に送る。
    // 応答成功時だけ待機行を除去し、有効時は DB コミットを確認するまで送信の不確定状態を残す。
    private void deliverLocked(Notification item, CoreCallMaintenance.NotificationCall admitted) {
        guard.lockWritableAccounts(item.userId());
        guard.checkBook(item.bookId());
        if (jdbc.queryForList("SELECT job_id FROM account_book_analysis_notification WHERE job_id=?",
                Long.class, item.jobId()).isEmpty()) {
            return;
        }

        // 送信前に不確定区間を記録し、既存のジョブ ID から同じ冪等キーを作る。
        admitted.beforeSend();
        core.post().uri("/internal/v1/accountbook/analysis-notifications")
                .header("Idempotency-Key", "accountbook-analysis-" + item.jobId())
                .body(item).retrieve().toBodilessEntity();
        jdbc.update("DELETE FROM account_book_analysis_notification WHERE job_id=?", item.jobId());
    }

    // 分析を確定したときの期間をそのまま送信する。
    private static Notification notification(ResultSet row) throws SQLException {
        return new Notification(row.getLong("job_id"), row.getLong("user_id"), row.getLong("account_book_id"),
                row.getObject("period_start", LocalDate.class), row.getObject("period_end_exclusive", LocalDate.class));
    }

    private record Notification(long jobId, long userId, long bookId, LocalDate start, LocalDate endExclusive) {
    }
}
