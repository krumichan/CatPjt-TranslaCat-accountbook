package jp.co.translacat.domain.accountbook.lifecycle;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import jp.co.translacat.domain.accountbook.common.account.AccountDirectory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** ガケイボの永続状態に基づいて、削除の遮断と完了を Core へ報告する。 */
@Service
public class AccountBookDeletionService {
    private static final List<String> BOOK_CHILDREN = List.of(
            "receipt_batch_registration", "account_book_invitation", "account_book_member",
            "account_book_monthly_goals", "account_book_transactions", "account_book_fixed_cost",
            "account_book_category");
    private static final List<String> AUDIT_TABLES = List.of(
            "account_book", "account_book_member", "account_book_invitation", "account_book_monthly_goals",
            "account_book_transactions", "currency", "exchange_rate", "receipt_keyword", "receipt_ocr_setting");

    private final JdbcTemplate jdbc;
    private final AccountBookWriteGuard guard;
    private ReplicaCloseCheck replicaClose;

    /** 本番では比較ビーンを配線する。未設定時は既存 V6 の処理だけを行う。 */
    @org.springframework.beans.factory.annotation.Autowired
    void installReplicaClose(ReplicaCloseCheck check) {
        this.replicaClose = check;
    }
    private final AccountDirectory accounts;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;

    /** アカウントやセッションを複製せず、Core 照会とガケイボ専用トランザクションを使う。 */
    public AccountBookDeletionService(JdbcTemplate jdbc, AccountBookWriteGuard guard, AccountDirectory accounts,
            PlatformTransactionManager transactions, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.guard = guard;
        this.accounts = accounts;
        this.tx = new TransactionTemplate(transactions);
        this.mapper = mapper;
    }

    /**
     * 最初のトランザクションでアカウントの書き込みを止める。
     * 後続の照会に失敗しても停止状態を保持し、同じ ID と内容の再送で処理を前進させる。
     */
    public Result request(long userId, Request request) {
        // 一度目の取引で書き込みを止める。後継者の Core 照会が失敗しても、この取引の確定は残る。
        String fingerprint = fingerprint(request);
        try {
            tx.executeWithoutResult(ignored -> begin(userId, request.operationId(), fingerprint));
        } catch (DuplicateKeyException alreadyUsed) {
            throw new Conflict();
        }

        // Core が後継候補に応答できない場合、対象なしとみなして帳簿を消去してはならない。
        try {
            return tx.execute(ignored -> finish(userId, request, fingerprint));
        } catch (AccountDirectory.Unavailable unavailable) {
            return status(userId, request.operationId());
        }
    }

    /** 削除マイグレーションと DB 接続が用意されているかを照会する。 */
    public boolean ready() {
        try {
            jdbc.queryForList("SELECT user_id FROM account_book_identity_guard WHERE 1=0");
            jdbc.queryForList("SELECT user_id FROM account_book_deletion_operation WHERE 1=0");
            jdbc.queryForList("SELECT account_book_id FROM account_book_closure WHERE 1=0");
            jdbc.queryForList("""
                    SELECT user_id, operation_id, requested_at_utc, decisions_json
                    FROM account_book_archive_disposition WHERE 1=0
                    """);
            return true;
        } catch (DataAccessException unavailable) {
            return false;
        }
    }

    /** 対象アカウントと操作 ID が一致する永続状態だけを返す。 */
    public Result status(long userId, UUID operationId) {
        Operation operation = find(userId);
        return operation == null || !operation.id().equals(operationId) ? null : result(userId, operation);
    }

    // 既存書き込みの確定を待ち、新規書き込みを止めてから待機・実行中ジョブの本文を破棄する。
    private void begin(long userId, UUID operationId, String fingerprint) {
        guard.lockIdentity(userId);
        Operation existing = find(userId);
        if (existing != null) {
            requireSame(existing, operationId, fingerprint);
            return;
        }

        // 停止の記録を作ってから本文と通知を消す。同じ要求の再受信は上の分岐で既存記録を使う。
        jdbc.update("""
                INSERT INTO account_book_deletion_operation (user_id, operation_id, request_fingerprint)
                VALUES (?, ?, ?)
                """, userId, operationId.toString(), fingerprint);
        cancelJobs("requested_by", userId);
        jdbc.update("DELETE FROM account_book_analysis_notification WHERE user_id=?", userId);
    }

    // アカウントから帳簿の昇順でロックを取り、外部処理の完了を確認できたときだけ削除を確定する。
    private Result finish(long userId, Request request, String fingerprint) {
        guard.lockIdentity(userId);
        Operation operation = find(userId);
        requireSame(operation, request.operationId(), fingerprint);
        if (operation.completedAt() != null) {
            return result(userId, operation);
        }

        // 所有する帳簿の処理方針を固定してからリースを確認する。実行中の処理が残る帳簿はまだ消さない。
        List<BookChange> changes = ownedBooksForCleanup(userId, operation.id());
        boolean pending = jobsStillRunning("requested_by", userId);
        for (var change : changes) {
            if (change.successor() == null && jobsStillRunning("account_book_id", change.bookId())) {
                pending = true;
            }
        }
        if (pending) {
            return result(userId, operation);
        }

        // 任意の比較を登録した操作は、閉鎖する全帳簿で確認が揃うまでここで止める。
        if (replicaClose != null && !replicaClose.capture(userId, operation.id(), request.requestedAtUtc(),
                changes.stream().filter(change -> change.successor() == null).map(BookChange::bookId).toList())) {
            return result(userId, operation);
        }

        // 元の共有データを維持し、後継のいない帳簿だけを外部キーの依存順に削除する。
        for (var change : changes) {
            if (change.successor() == null) {
                deleteBook(change.bookId());
            } else {
                transferBook(change);
            }
        }
        removePersonalReferences(userId);
        scrubAudit(userId, request);

        // 旧保管側に必要な決定だけを同じトランザクションで保存する。
        saveArchiveDisposition(userId, request, changes);

        // 後続の再送が最初の完了時刻を読み出せるよう、データと一緒に完了を保存する。
        Instant now = Instant.now();
        jdbc.update("""
                UPDATE account_book_deletion_operation SET completed_at_utc=?
                WHERE user_id=? AND operation_id=?
                """, now.toString(), userId, operation.id().toString());
        return new Result(operation.id(), userId, Status.COMPLETED, now);
    }

    // メンバー・招待の帳簿も同じロックに参加させることで、別の削除が直前に渡した帳簿も拾う。
    private List<BookChange> ownedBooksForCleanup(long userId, UUID operationId) {
        List<Long> ids = jdbc.queryForList("""
                SELECT id FROM account_book WHERE user_id=?
                UNION SELECT account_book_id FROM account_book_member WHERE user_id=?
                UNION SELECT account_book_id FROM account_book_invitation WHERE inviter_user_id=? OR invitee_user_id=?
                ORDER BY 1
                """, Long.class, userId, userId, userId, userId);

        // 候補を昇順でロックして現在の所有者を読み直す。候補抽出後に移管された帳簿もここで判定する。
        var changes = new ArrayList<BookChange>();
        for (long id : ids) {
            var owner = guard.lockBookOwner(id);
            if (owner.isEmpty() || owner.getAsLong() != userId) {
                continue;
            }

            Long successor = guard.isClosing(id) ? null : selectSuccessor(id, userId);
            // 後継者がいない帳簿を閉鎖として登録し、新しい仕事を防いでから残っている仕事を止める。
            if (successor == null) {
                jdbc.update("""
                        INSERT INTO account_book_closure (account_book_id, operation_id) VALUES (?, ?)
                        ON DUPLICATE KEY UPDATE account_book_id=account_book_id
                        """, id, operationId.toString());
                cancelJobs("account_book_id", id);
                jdbc.update("DELETE FROM account_book_analysis_notification WHERE account_book_id=?", id);
            }
            changes.add(new BookChange(id, successor));
        }
        return changes;
    }

    // 入会順を保ち、Core とローカルフェンスの双方で有効と分かる最初のメンバーを選ぶ。
    // 現所有者を除いた有効な所属を登録順に確認し、Core が利用可能と判定した最初の後継者を返す。
    // 該当者がいなければ null。照会障害は後継者なしとは扱わず、呼び出し側へ伝える。
    private Long selectSuccessor(long bookId, long userId) {
        List<Long> members = jdbc.queryForList("""
                SELECT user_id FROM account_book_member
                WHERE account_book_id=? AND user_id<>? AND deleted=false ORDER BY id
                """, Long.class, bookId, userId);

        // 帳簿内の候補順を維持し、先に削除フェンスを見てから Core にアカウントの状態を確認する。
        for (long candidate : members) {
            if (!guard.isBlocked(candidate) && accounts.isActive(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    // DB のジョブリースを維持して実行中の結果と新規のプロバイダー呼び出しを遮断する。
    private void cancelJobs(String column, long id) {
        jdbc.update("""
                UPDATE account_book_spending_analysis_job
                SET status=CASE WHEN status='QUEUED' THEN 'CANCELED' ELSE 'CANCELING' END, request_json=NULL
                WHERE %s=? AND status IN ('QUEUED', 'RUNNING')
                """.formatted(column), id);
    }

    // 対象ジョブのリースが切れていれば結果なしで確定する。生存中は再照会が必要。
    private boolean jobsStillRunning(String column, long id) {
        jdbc.update("""
                UPDATE account_book_spending_analysis_job
                SET status='CANCELED', request_json=NULL, lease_until=NULL, error_code=NULL
                WHERE %s=? AND status='CANCELING' AND (lease_until IS NULL OR lease_until<=?)
                """.formatted(column), id, Timestamp.from(Instant.now()));

        // 期限切れを確定した後も残る行だけを待つ。呼び出し元はその間、帳簿の消去を保留する。
        return !jdbc.queryForList("""
                SELECT id FROM account_book_spending_analysis_job
                WHERE %s=? AND status IN ('RUNNING','CANCELING')
                """.formatted(column), Long.class, id).isEmpty();
    }

    // 帳簿行と後継メンバーの OWNER 権限を一緒に確定する。
    private void transferBook(BookChange change) {
        jdbc.update("UPDATE account_book SET user_id=? WHERE id=?", change.successor(), change.bookId());
        int updated = jdbc.update("""
                UPDATE account_book_member SET role='OWNER'
                WHERE account_book_id=? AND user_id=? AND deleted=false
                """, change.bookId(), change.successor());

        // 役割を変更できなければ取引全体を失敗させ、帳簿行だけが別の所有者にならないようにする。
        if (updated != 1) {
            throw new IllegalStateException("Successor membership changed during book transfer");
        }
    }

    // ガケイボ専用の子行だけを削除し、分析履歴・作業・閉鎖マーカーは外部キーに従う。
    private void deleteBook(long bookId) {
        for (String child : BOOK_CHILDREN) {
            jdbc.update("DELETE FROM " + child + " WHERE account_book_id=?", bookId);
        }

        // 明示的に処理する子行を消し終えてから、親行と外部キーで従属する行を削除する。
        jdbc.update("DELETE FROM account_book WHERE id=?", bookId);
    }

    // 共有の分析結果は残したまま、本人の通知、招待、登録キーと識別子を整理する。
    private void removePersonalReferences(long userId) {
        jdbc.update("DELETE FROM account_book_analysis_notification WHERE user_id=?", userId);
        jdbc.update("DELETE FROM account_book_invitation WHERE inviter_user_id=? OR invitee_user_id=?", userId, userId);
        jdbc.update("DELETE FROM account_book_member WHERE user_id=?", userId);
        jdbc.update("DELETE FROM receipt_batch_registration WHERE user_id=?", userId);

        // 本人の参照を消した後、共有結果を残せるよう記録の作成者だけを匿名化する。
        jdbc.update("""
                UPDATE account_book_spending_analysis_job SET requested_by=0, request_json=NULL
                WHERE requested_by=?
                """, userId);
        jdbc.update("UPDATE account_book_spending_analysis SET created_by=0 WHERE created_by=?", userId);
    }

    // 削除要求の時刻より後の同じ監査名は別の主体であり得るため、更新対象から外す。
    // 要求時刻以前の作成・更新欄にある本人の監査識別子を匿名化する。
    // 旧識別子と USER 形式の両方を照合する。削除操作を確定するトランザクション内で呼ぶ。
    private void scrubAudit(long userId, Request request) {
        Timestamp cutoff = Timestamp.from(request.requestedAtUtc());
        String accountAudit = "USER:" + userId;

        // 保存対象を既知の監査欄に限定し、削除要求より後に記録された主体は書き換えない。
        for (String table : AUDIT_TABLES) {
            scrubColumn(table, "created_by", "created_at", request.auditIdentity(), accountAudit, cutoff);
            scrubColumn(table, "updated_by", "updated_at", request.auditIdentity(), accountAudit, cutoff);
        }
        scrubColumn("receipt_batch_registration", "created_by", "created_at", request.auditIdentity(), accountAudit,
                cutoff);
    }

    // 既存の監査カラムだけに匿名化を適用する。
    private void scrubColumn(String table, String identity, String date, String auditIdentity,
            String accountAudit, Timestamp cutoff) {
        jdbc.update("UPDATE " + table + " SET " + identity + "='DELETED' WHERE " + date
                        + "<=? AND (" + identity + "=? OR " + identity + "=?)",
                cutoff, auditIdentity, accountAudit);
    }

    /**
     * 完了が確定した同一 ID の判断だけを返す。旧版で完了した操作や保留中の操作には証跡を作らない。
     */
    public ArchiveDispositionProof archiveDisposition(long userId, UUID operationId) {
        return jdbc.query("""
                SELECT op.completed_at_utc, proof.requested_at_utc, proof.decisions_json
                FROM account_book_deletion_operation op
                JOIN account_book_archive_disposition proof
                  ON proof.user_id=op.user_id AND proof.operation_id=op.operation_id
                WHERE op.user_id=? AND op.operation_id=? AND op.completed_at_utc IS NOT NULL
                """, (row, index) -> new ArchiveDispositionProof("accountbook-archive-disposition-v1", operationId, userId,
                        Instant.parse(row.getString("requested_at_utc")),
                        Instant.parse(row.getString("completed_at_utc")),
                        readArchiveDecisions(row.getString("decisions_json"))),
                userId, operationId.toString()).stream().findFirst().orElse(null);
    }

    // 帳簿番号・維持か閉鎖か・後継 ID のみ保持する。空のリストも明示的に記録する。
    private void saveArchiveDisposition(long userId, Request request, List<BookChange> changes) {
        var decisions = changes.stream().map(change -> new ArchiveBookDecision(
                change.bookId(), change.successor() == null ? ArchiveAction.CLOSE : ArchiveAction.TRANSFER,
                change.successor())).toList();
        try {
            jdbc.update("""
                    INSERT INTO account_book_archive_disposition(user_id,operation_id,requested_at_utc,decisions_json)
                    VALUES (?,?,?,?)
                    """, userId, request.operationId().toString(), request.requestedAtUtc().toString(),
                    mapper.writeValueAsString(decisions));
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Cannot record accountbook archive disposition", invalid);
        }
    }

    // 壊れた証跡を空の完了として返さない。
    private List<ArchiveBookDecision> readArchiveDecisions(String json) {
        try {
            var decisions = mapper.readValue(json, new TypeReference<List<ArchiveBookDecision>>() {});
            return List.copyOf(decisions);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Invalid accountbook archive disposition", invalid);
        }
    }

    /** 旧保管側が採用できる帳簿別の判断。 */
    public enum ArchiveAction { TRANSFER, CLOSE }

    /** 後継 ID は TRANSFER にのみ含む。 */
    public record ArchiveBookDecision(long bookId, ArchiveAction decision, Long successorId) {}

    /** 合意した操作と時刻に結び付けた削除完了の証跡。 */
    public record ArchiveDispositionProof(String version, UUID operationId, long userId, Instant requestedAtUtc,
            Instant completedAtUtc, List<ArchiveBookDecision> books) {}

    // 一件の操作を読む。呼び出し元の対象アカウントロックがあれば再送と競合しない。
    private Operation find(long userId) {
        return jdbc.query("""
                SELECT operation_id, request_fingerprint, completed_at_utc
                FROM account_book_deletion_operation WHERE user_id=?
                """, (row, index) -> {
            String completed = row.getString("completed_at_utc");
            return new Operation(UUID.fromString(row.getString("operation_id")), row.getString("request_fingerprint"),
                    completed == null ? null : Instant.parse(completed));
        }, userId).stream().findFirst().orElse(null);
    }

    // 操作 ID に加えて時刻・監査名の同一性も確かめ、矛盾した再送を実行しない。
    private static void requireSame(Operation operation, UUID id, String fingerprint) {
        if (operation == null || !operation.id().equals(id) || !operation.fingerprint().equals(fingerprint)) {
            throw new Conflict();
        }
    }

    // 監査識別子の原文を永続化せず、同じ要求を照合する。
    // 要求日時と任意の監査識別子から、再送時に同じ削除要求か照合する SHA-256 を得る。
    private static String fingerprint(Request request) {
        String audit = request.auditIdentity() == null ? "" : request.auditIdentity();
        // 日時と監査識別子の境界を保った同じ UTF-8 入力で、最初の要求と再送を比較する。
        var input = (request.requestedAtUtc() + "\n" + audit).getBytes(StandardCharsets.UTF_8);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    // 永続化した完了時刻から応答を作る。状態照会と同一要求の再送で同じ完了時刻を返す。
    private static Result result(long userId, Operation operation) {
        Status status = operation.completedAt() == null ? Status.PENDING : Status.COMPLETED;
        return new Result(operation.id(), userId, status, operation.completedAt());
    }

    private record Operation(UUID id, String fingerprint, Instant completedAt) {
    }

    private record BookChange(long bookId, Long successor) {
    }

    /** Core が再試行のたびに保持する削除要求。 */
    public record Request(UUID operationId, Instant requestedAtUtc, String auditIdentity) {
    }

    /** Core が判断するガケイボ削除の永続状態。 */
    public enum Status { PENDING, COMPLETED }

    /** アカウントと操作 ID の組を再確認できる削除応答。 */
    public record Result(UUID operationId, long userId, Status status, Instant completedAtUtc) {
    }

    /** 受信済み操作と矛盾した再送を示す。 */
    public static final class Conflict extends RuntimeException {
    }
}
