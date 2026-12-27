package jp.co.translacat.domain.accountbook.lifecycle;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.accountbook.common.account.AccountDirectory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** ガケイボの永続的な脱退境界を専用の合成 DB で検証する。 */
class AccountBookArchiveDispositionTest {
    private static final long OWNER = 10L;
    private static final long EARLIER = 11L;
    private static final long SUCCESSOR = 12L;
    private static final long SHARED = 101L;
    private static final long SOLE = 102L;
    private JdbcTemplate jdbc;
    private AccountBookWriteGuard guard;
    private AccountBookDeletionService service;
    private TransactionTemplate transaction;
    private AccountDirectory directory;

    /** 合成 ID と処理に使う列だけを、テストごとの MySQL 互換 H2 に作る。 */
    @BeforeEach
    void prepare() {
        var source = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(source);
        var manager = new DataSourceTransactionManager(source);
        transaction = new TransactionTemplate(manager);
        guard = new AccountBookWriteGuard(jdbc);
        directory = mock(AccountDirectory.class);
        service = new AccountBookDeletionService(jdbc, guard, directory, manager, new ObjectMapper());

        // 監査列と外部キーは脱退処理が使う副作用を観測する最小構成にする。
        String audit = """
                , created_by VARCHAR(100), updated_by VARCHAR(100),
                created_at TIMESTAMP, updated_at TIMESTAMP
                """;
        jdbc.execute("CREATE TABLE account_book (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL" + audit + ")");
        String child = "account_book_id BIGINT REFERENCES account_book(id)";
        jdbc.execute("CREATE TABLE account_book_member (id BIGINT PRIMARY KEY," + child
                + ",user_id BIGINT,role VARCHAR(20),deleted BOOLEAN" + audit + ")");
        jdbc.execute("CREATE TABLE account_book_invitation (id BIGINT PRIMARY KEY," + child
                + ",inviter_user_id BIGINT,invitee_user_id BIGINT" + audit + ")");
        jdbc.execute("CREATE TABLE account_book_transactions (id BIGINT PRIMARY KEY," + child
                + ",amount DECIMAL(28,8),exchange_rate DECIMAL(38,18)" + audit + ")");
        jdbc.execute("CREATE TABLE account_book_monthly_goals (id BIGINT PRIMARY KEY," + child + audit + ")");
        jdbc.execute("CREATE TABLE account_book_fixed_cost (id BIGINT PRIMARY KEY," + child + ")");
        jdbc.execute("CREATE TABLE account_book_category (id BIGINT PRIMARY KEY," + child + ")");
        jdbc.execute("CREATE TABLE receipt_batch_registration (id BIGINT PRIMARY KEY," + child
                + ",user_id BIGINT,idempotency_key VARCHAR(100),UNIQUE(account_book_id,user_id,idempotency_key)"
                + audit + ")");
        for (String table : List.of("currency", "exchange_rate", "receipt_keyword", "receipt_ocr_setting")) {
            jdbc.execute("CREATE TABLE " + table + " (id BIGINT PRIMARY KEY" + audit + ")");
        }

        // 子のジョブ・履歴・閉鎖情報は親が消えたときだけ連動して消える。
        String cascade = child + " ON DELETE CASCADE";
        jdbc.execute("CREATE TABLE account_book_spending_analysis (id BIGINT PRIMARY KEY," + cascade
                + ",created_by BIGINT)");
        jdbc.execute("CREATE TABLE account_book_spending_analysis_job (id BIGINT PRIMARY KEY," + cascade
                + ",requested_by BIGINT,status VARCHAR(20),request_json VARCHAR(200),lease_until TIMESTAMP,"
                + "error_code VARCHAR(100))");
        jdbc.execute("CREATE TABLE account_book_analysis_notification (id BIGINT PRIMARY KEY," + cascade + ","
                + "job_id BIGINT REFERENCES account_book_spending_analysis_job(id) ON DELETE CASCADE,user_id BIGINT)");
        jdbc.execute("CREATE TABLE account_book_identity_guard (user_id BIGINT PRIMARY KEY)");
        jdbc.execute("CREATE TABLE account_book_deletion_operation (user_id BIGINT PRIMARY KEY REFERENCES "
                + "account_book_identity_guard(user_id),operation_id VARCHAR(36) UNIQUE,"
                + "request_fingerprint VARCHAR(64),completed_at_utc VARCHAR(40))");
        jdbc.execute("CREATE TABLE account_book_archive_disposition (user_id BIGINT PRIMARY KEY,"
                + "operation_id VARCHAR(36) UNIQUE,requested_at_utc VARCHAR(40),decisions_json VARCHAR(4000))");
        jdbc.execute("CREATE TABLE account_book_closure (account_book_id BIGINT PRIMARY KEY REFERENCES "
                + "account_book(id) ON DELETE CASCADE,operation_id VARCHAR(36))");
    }

    /** 後継者照会が失敗しても書き込み停止を残し、同一要求の再送だけで完了する。 */
    @Test
    void fencesAndTransfersWithoutRestoringOrRepricingSharedRows() {
        jdbc.update("INSERT INTO account_book(id,user_id) VALUES (?,?),(?,?)", SHARED, OWNER, SOLE, OWNER);
        jdbc.update("INSERT INTO account_book_member(id,account_book_id,user_id,role,deleted) VALUES "
                + "(1,101,10,'OWNER',false),(2,101,11,'MEMBER',false),(3,101,12,'MEMBER',false),"
                + "(4,102,10,'OWNER',false)");
        jdbc.update("INSERT INTO account_book_transactions(id,account_book_id,amount,exchange_rate,"
                + "created_by,created_at) VALUES (1,101,125.12500001,0.123456789012345678,'USER:10',"
                + "TIMESTAMP '2026-01-01 00:00:00'),(2,102,999,NULL,NULL,NULL)");
        jdbc.update("INSERT INTO account_book_invitation(id,account_book_id,inviter_user_id,invitee_user_id) "
                + "VALUES (8,101,12,10)");
        jdbc.update("INSERT INTO receipt_batch_registration(id,account_book_id,user_id,idempotency_key) "
                + "VALUES (1,101,10,'old-key'),(2,101,12,'kept-key')");
        jdbc.update("INSERT INTO account_book_spending_analysis VALUES (1,101,10)");
        jdbc.update("INSERT INTO account_book_spending_analysis_job VALUES "
                + "(1,102,10,'RUNNING','fixture',DATEADD('HOUR',1,CURRENT_TIMESTAMP),NULL)");
        jdbc.update("INSERT INTO account_book_analysis_notification VALUES (1,102,1,10)");
        when(directory.isActive(EARLIER)).thenThrow(new AccountDirectory.Unavailable()).thenReturn(false);
        when(directory.isActive(SUCCESSOR)).thenReturn(true);
        var request = new AccountBookDeletionService.Request(UUID.randomUUID(),
                Instant.parse("2026-12-27T00:00:00Z"), "audit-fixture");

        // Core が失敗しても親や共同明細を消さない。新規書き込みは既に拒否している。
        assertThat(service.request(OWNER, request).status()).isEqualTo(AccountBookDeletionService.Status.PENDING);
        assertThat(service.archiveDisposition(OWNER, request.operationId())).isNull();
        assertThat(guard.isBlocked(OWNER)).isTrue();
        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> guard.lockWritableAccounts(OWNER)))
                .isInstanceOf(AccountBookWriteGuard.Rejected.class);
        assertThat(jdbc.queryForObject("SELECT user_id FROM account_book WHERE id=101", Long.class))
                .isEqualTo(OWNER);

        // 後継候補が有効でも未終了のリースがあれば単独帳簿を閉鎖状態に留める。
        assertThat(service.request(OWNER, request).status()).isEqualTo(AccountBookDeletionService.Status.PENDING);
        assertThat(guard.isClosing(SOLE)).isTrue();
        assertThat(jdbc.queryForObject("SELECT status FROM account_book_spending_analysis_job WHERE id=1",
                String.class)).isEqualTo("CANCELING");
        jdbc.update("UPDATE account_book_spending_analysis_job SET lease_until=NULL WHERE id=1");

        // 完了は共同明細・精度・他人の登録キーを保存し、古い個人参照だけを除去する。
        var completed = service.request(OWNER, request);
        assertThat(completed.status()).isEqualTo(AccountBookDeletionService.Status.COMPLETED);
        assertThat(service.request(OWNER, request)).isEqualTo(completed);
        var proof = service.archiveDisposition(OWNER, request.operationId());
        assertThat(proof.requestedAtUtc()).isEqualTo(request.requestedAtUtc());
        assertThat(proof.completedAtUtc()).isEqualTo(completed.completedAtUtc());
        assertThat(proof.books()).containsExactly(
                new AccountBookDeletionService.ArchiveBookDecision(SHARED,
                        AccountBookDeletionService.ArchiveAction.TRANSFER, SUCCESSOR),
                new AccountBookDeletionService.ArchiveBookDecision(SOLE,
                        AccountBookDeletionService.ArchiveAction.CLOSE, null));
        assertThat(service.archiveDisposition(SUCCESSOR, request.operationId())).isNull();
        assertThat(service.status(OWNER, request.operationId())).isEqualTo(completed);
        assertThat(service.status(SUCCESSOR, request.operationId())).isNull();
        assertThatThrownBy(() -> service.request(OWNER, new AccountBookDeletionService.Request(
                request.operationId(), request.requestedAtUtc(), "different")))
                .isInstanceOf(AccountBookDeletionService.Conflict.class);
        assertThat(jdbc.queryForObject("SELECT user_id FROM account_book WHERE id=101", Long.class))
                .isEqualTo(SUCCESSOR);
        assertThat(jdbc.queryForObject("SELECT role FROM account_book_member WHERE user_id=12", String.class))
                .isEqualTo("OWNER");
        assertThat(jdbc.queryForObject("SELECT amount FROM account_book_transactions", BigDecimal.class))
                .isEqualTo(new BigDecimal("125.12500001"));
        assertThat(jdbc.queryForObject("SELECT exchange_rate FROM account_book_transactions", BigDecimal.class))
                .isEqualTo(new BigDecimal("0.123456789012345678"));
        assertThat(jdbc.queryForObject("SELECT created_by FROM account_book_transactions", String.class))
                .isEqualTo("DELETED");
        assertThat(jdbc.queryForObject("SELECT created_by FROM account_book_spending_analysis", Long.class))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT user_id FROM receipt_batch_registration", Long.class))
                .isEqualTo(SUCCESSOR);
        assertThat(count("account_book", "id=102")).isZero();
        assertThat(count("account_book_invitation", "invitee_user_id=10")).isZero();
        assertThat(count("account_book_spending_analysis_job", "account_book_id=102")).isZero();
        assertThat(count("account_book_analysis_notification", "user_id=10")).isZero();
        assertThat(guard.isBlocked(OWNER)).isTrue();
    }

    /** 元の帳簿がない場合も、後日復元の禁止に使う永続的なフェンスと ACK を残す。 */
    @Test
    void absenceIsACompletedFenceRatherThanAnInvitationToRestore() {
        var request = new AccountBookDeletionService.Request(UUID.randomUUID(),
                Instant.parse("2026-12-27T00:00:00Z"), "synthetic-no-books");
        var done = service.request(99L, request);
        assertThat(done.status()).isEqualTo(AccountBookDeletionService.Status.COMPLETED);
        assertThat(service.request(99L, request)).isEqualTo(done);
        assertThat(service.archiveDisposition(99L, request.operationId()).books()).isEmpty();
        jdbc.update("DELETE FROM account_book_archive_disposition WHERE user_id=99");
        assertThat(service.archiveDisposition(99L, request.operationId())).isNull();
        assertThat(service.request(99L, request)).isEqualTo(done);
        assertThat(service.archiveDisposition(99L, request.operationId())).isNull();
        assertThat(guard.isBlocked(99L)).isTrue();
        assertThat(count("account_book", "user_id=99")).isZero();
        verifyNoInteractions(directory);
    }

    /** 専用キーなしで証跡を読めず、書き込み停止中も既存の証跡だけを取得できる。 */
    @Test
    void proofRequiresTheDeletionKeyEvenWhenReadOnly() throws Exception {
        var request = new AccountBookDeletionService.Request(UUID.randomUUID(),
                Instant.parse("2026-12-27T00:00:00Z"), null);
        service.request(88L, request);
        String key = "synthetic-deletion-key-".repeat(2);
        var mvc = MockMvcBuilders.standaloneSetup(new AccountBookDeletionController(service, key, false)).build();
        String path = "/internal/v1/accountbook/account-deletions/88/" + request.operationId() + "/archive-disposition";
        mvc.perform(get(path).header("X-API-KEY", "wrong")).andExpect(status().isForbidden());
        mvc.perform(get(path).header("X-API-KEY", key)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.version").value("accountbook-archive-disposition-v1"))
                .andExpect(jsonPath("$.userId").value(88));
    }

    // 固定テスト SQL だけで行有無を検査する。
    private long count(String table, String predicate) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE " + predicate, Long.class);
    }
}
