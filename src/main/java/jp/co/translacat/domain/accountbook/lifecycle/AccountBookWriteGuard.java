package jp.co.translacat.domain.accountbook.lifecycle;

import java.util.Arrays;
import java.util.OptionalLong;
import jp.co.translacat.global.security.UserPrincipal;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** アカウント削除と帳簿変更が同じ DB の行をロックするための境界。 */
@Component
public class AccountBookWriteGuard {
    private final JdbcTemplate jdbc;

    /** ガケイボ専用データソースにガードを置く。 */
    public AccountBookWriteGuard(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 変更ではアカウント行をロックし、照会では確定済みの削除フェンスを確認する。 */
    public void checkAccount(long userId) {
        if (writing()) {
            lockWritableAccounts(userId);
            return;
        }
        if (isBlocked(userId)) {
            throw new Rejected("ACCOUNT_BOOK_ACCOUNT_DELETING");
        }
    }

    /** 管理 API の書き込み主体を削除と直列化する。内部バッチにはユーザー主体がない。 */
    public void checkCurrentAccount() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof UserPrincipal principal) {
            checkAccount(principal.id());
        }
    }

    /** 招待など複数の当事者は ID 昇順でロックする。帳簿ロックより先に呼ぶ。 */
    public void lockWritableAccounts(long... ids) {
        Arrays.stream(ids).distinct().sorted().forEach(id -> {
            lockIdentity(id);
            if (isBlocked(id)) {
                throw new Rejected("ACCOUNT_BOOK_ACCOUNT_DELETING");
            }
        });
    }

    /** 完了を含む削除操作の存在を返す。削除済み ID は再利用しない。 */
    public boolean isBlocked(long userId) {
        return !jdbc.queryForList(
                "SELECT user_id FROM account_book_deletion_operation WHERE user_id=?", Long.class, userId).isEmpty();
    }

    /** 帳簿が閉鎖中なら拒否し、変更時はトランザクション完了まで帳簿行もロックする。 */
    public void checkBook(long bookId) {
        if (writing()) {
            lockBookOwner(bookId);
        }
        if (isClosing(bookId)) {
            throw new Rejected("ACCOUNT_BOOK_CLOSING");
        }
    }

    /**
     * 書き込みトランザクション内で指定アカウントのガード行を確保し、コミットまでほかの書き込みと直列化する。
     * 呼び出し元に有効な書き込みトランザクションがなければ IllegalStateException。複数 ID では昇順で取得する。
     */
    public void lockIdentity(long userId) {
        requireWriting();

        // 対象がまだ存在しなくてもロックできる共通の行を先に作成する。
        jdbc.update("""
                INSERT INTO account_book_identity_guard (user_id) VALUES (?)
                ON DUPLICATE KEY UPDATE user_id=user_id
                """, userId);

        // 照会でも同じ行の排他ロックを取り、トランザクションの外へ更新を逃がさない。
        jdbc.queryForObject(
                "SELECT user_id FROM account_book_identity_guard WHERE user_id=? FOR UPDATE", Long.class, userId);
    }

    /** 帳簿をロックして現在の所有者を返す。存在しなければ空。 */
    public OptionalLong lockBookOwner(long bookId) {
        requireWriting();
        return jdbc.queryForList("SELECT user_id FROM account_book WHERE id=? FOR UPDATE", Long.class, bookId)
                .stream().mapToLong(Long::longValue).findFirst();
    }

    /** 外部の分析処理を待つため書き込みを停止した帳簿かを返す。 */
    public boolean isClosing(long bookId) {
        return !jdbc.queryForList(
                "SELECT account_book_id FROM account_book_closure WHERE account_book_id=?", Long.class, bookId)
                .isEmpty();
    }

    // トランザクション終了までロックが維持される場合だけロックする。
    private static boolean writing() {
        return TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly();
    }

    private static void requireWriting() {
        if (!writing()) {
            throw new IllegalStateException("Accountbook guard needs a write transaction");
        }
    }

    /** 削除処理によって操作を拒否したことを示す。 */
    public static final class Rejected extends RuntimeException {
        private Rejected(String code) {
            super(code);
        }
    }
}
