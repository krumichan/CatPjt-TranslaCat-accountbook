package jp.co.translacat.domain.accountbook.lifecycle;

import java.security.MessageDigest;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 明示認可された一つの帳簿・削除操作に限り、閉鎖直前の複製一致を記録する。 */
@Component
public class ReplicaCloseCheck {
    private static final String VERSION = "replica-close-v1";
    private final JdbcTemplate jdbc;
    private final AccountBookWriteGuard guard;
    private final ReplicaCloseScope scope;
    private final String generation;
    private final byte[] seal;
    private final byte[] accessKey;
    private final PrivateKey signer;
    private final boolean writer;
    private final Clock clock;

    /** 両方の専用鍵と固定世代を指定した場合だけ比較を許可する。部分設定は起動時に拒否する。 */
    public ReplicaCloseCheck(JdbcTemplate jdbc, AccountBookWriteGuard guard,
            @Value("${accountbook.replica-close.generation:}") String generation,
            @Value("${accountbook.replica-close.seal:}") String seal,
            @Value("${accountbook.replica-close.access-key:}") String accessKey,
            @Value("${accountbook.replica-close.signing-key:}") String signingKey,
            @Value("${accountbook.write-enabled:false}") boolean writer) {
        this.jdbc = jdbc;
        this.guard = guard;
        this.scope = new ReplicaCloseScope(jdbc);
        this.generation = generation;
        this.clock = Clock.systemUTC();
        boolean disabled = generation.isEmpty() && seal.isEmpty() && accessKey.isEmpty() && signingKey.isEmpty();
        if (!disabled && (!generation.matches("accountbook-[0-9]{8}-v[1-9][0-9]{0,6}")
                || !accessKey.matches("[!-~]{32,128}") || seal.equals(accessKey))) {
            throw new IllegalArgumentException("Invalid replica-close configuration");
        }
        this.seal = disabled ? new byte[0] : ReplicaCloseScope.decodeTag(seal);
        this.accessKey = accessKey.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        this.signer = disabled ? null : signer(signingKey);
        this.writer = writer;
    }

    /** 既存削除 API と異なる方向鍵を用いる。未配置時は別経路全体を閉じる。 */
    public boolean authorized(String supplied) {
        return enabled() && supplied != null && supplied.matches("[!-~]{32,128}")
                && MessageDigest.isEqual(accessKey, supplied.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    /** 既存の削除操作を開始せず、申請者が現在保有する非表示帳簿の同一比較を一回だけ認可する。 */
    @Transactional
    public boolean approve(long owner, UUID operation, Approval input) {
        if (!enabled() || owner <= 0 || operation == null || !valid(input)) {
            return false;
        }
        byte[] expected = ReplicaCloseScope.decodeTag(input.expectedTag());
        guard.lockIdentity(owner);
        Boolean replay = existingApproval(owner, operation, input, expected);
        if (replay != null) {
            return replay;
        }
        if (!input.expiresAtUtc().isAfter(clock.instant())) {
            return false;
        }
        List<Boolean> operationConflict = jdbc.query("""
                SELECT operation_id<>? OR completed_at_utc IS NOT NULL
                FROM account_book_deletion_operation WHERE user_id=? FOR SHARE
                """, (row, index) -> row.getBoolean(1), operation.toString(), owner);
        if (operationConflict.contains(Boolean.TRUE) || !safeBook(owner, input.bookId())) {
            return false;
        }

        // 同一所有者の受付・終了と直列にし、期限切れ ticket を新しい本文へ差し替えない。
        jdbc.update("""
                INSERT INTO account_book_replica_close_check
                    (operation_id,user_id,book_id,generation,ticket,requested_at,expires_at,expected_tag)
                VALUES (?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE book_id=book_id
                """, operation.toString(), owner, input.bookId(), generation, input.ticket().toString(),
                input.requestedAtUtc().toString(), utc(input.expiresAtUtc()), expected);
        return Boolean.TRUE.equals(existingApproval(owner, operation, input, expected));
    }

    // ロック後の同じ申請は完了後でも同じチケットとして扱い、別申請には上書きしない。
    private Boolean existingApproval(long owner, UUID operation, Approval input, byte[] expected) {
        return jdbc.query("""
                SELECT user_id,generation,ticket,requested_at,expires_at,expected_tag
                FROM account_book_replica_close_check WHERE operation_id=? AND book_id=? FOR SHARE
                """, (row, index) -> row.getLong("user_id") == owner
                        && generation.equals(row.getString("generation"))
                        && input.ticket().toString().equals(row.getString("ticket"))
                        && input.requestedAtUtc().toString().equals(row.getString("requested_at"))
                        && utc(input.expiresAtUtc()).equals(row.getObject("expires_at", LocalDateTime.class))
                        && MessageDigest.isEqual(expected, row.getBytes("expected_tag")),
                operation.toString(), input.bookId()).stream().findFirst().orElse(null);
    }

    /** 正本閉鎖の直前に認可全件を照合する。比較対象の差異は V6 側でも閉鎖を保留する。 */
    boolean capture(long owner, UUID operation, Instant requestedAt, List<Long> closes) {
        var rows = jdbc.query("""
                SELECT book_id,ticket,expires_at,expected_tag,requested_at,generation
                FROM account_book_replica_close_check WHERE operation_id=? AND user_id=? ORDER BY book_id FOR UPDATE
                """, (row, index) -> new Pending(row.getLong("book_id"), UUID.fromString(row.getString("ticket")),
                row.getObject("expires_at", LocalDateTime.class).toInstant(ZoneOffset.UTC), row.getBytes("expected_tag"),
                row.getString("requested_at"), row.getString("generation")), operation.toString(), owner);
        if (!enabled()) {
            return rows.isEmpty();
        }
        for (Pending pending : rows) {
            long book = pending.book();
            if (!closes.contains(book) || !pending.expires().isAfter(clock.instant())
                    || !generation.equals(pending.generation()) || !requestedAt.toString().equals(pending.requested())
                    || !safeBook(owner, book)) {
                return false;
            }
            byte[] tag = scope.tag(seal, generation, operation, owner, book, pending.ticket(), requestedAt, pending.expires());
            if (tag == null) {
                return false;
            }
            boolean same = MessageDigest.isEqual(tag, pending.expected());
            Arrays.fill(tag, (byte) 0);
            if (!same) {
                return false;
            }
        }

        // 全件一致の後だけ、その閉鎖と同一コミットで状態を記録する。
        if (!rows.isEmpty() && jdbc.update("""
                    UPDATE account_book_replica_close_check SET matched=TRUE
                    WHERE operation_id=? AND user_id=? AND expires_at>UTC_TIMESTAMP(6)
                    """, operation.toString(), owner) != rows.size()) {
            throw new IllegalStateException("Replica approval expired during CLOSE");
        }
        return true;
    }

    /** V6 の同じコミットと CLOSE が存在する期限内の一致だけを返す。本文・タグは返さない。 */
    @Transactional(readOnly = true)
    public Receipt receipt(long owner, UUID operation, long book, UUID ticket) {
        if (!enabled() || owner <= 0 || book <= 0 || operation == null || ticket == null) {
            return null;
        }
        Receipt raw = jdbc.query("""
                SELECT c.requested_at,c.expires_at,op.completed_at_utc
                FROM account_book_replica_close_check c
                JOIN account_book_deletion_operation op ON op.user_id=c.user_id AND op.operation_id=c.operation_id
                JOIN account_book_archive_disposition p ON p.user_id=c.user_id AND p.operation_id=c.operation_id
                WHERE c.user_id=? AND c.operation_id=? AND c.book_id=? AND c.ticket=? AND c.generation=?
                    AND c.matched=TRUE AND c.expires_at>UTC_TIMESTAMP(6)-INTERVAL 7 DAY AND op.completed_at_utc IS NOT NULL
                    AND p.requested_at_utc=c.requested_at
                    AND JSON_CONTAINS(p.decisions_json, JSON_OBJECT('bookId',c.book_id,'decision','CLOSE'))=1
                """, (row, index) -> new Receipt(VERSION, generation, operation, owner, book, ticket,
                Instant.parse(row.getString("requested_at")),
                row.getObject("expires_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                Instant.parse(row.getString("completed_at_utc")), null),
                owner, operation.toString(), book, ticket.toString(), generation).stream().findFirst().orElse(null);
        if (raw == null || !raw.completedAtUtc().isBefore(raw.expiresAtUtc())) {
            return null;
        }
        return new Receipt(raw.version(), raw.generation(), raw.operationId(), raw.userId(), raw.bookId(), raw.ticket(),
                raw.requestedAtUtc(), raw.expiresAtUtc(), raw.completedAtUtc(), attest(raw));
    }

    /** 比較承認と結果は期限後に物理削除する。無効化前にも管理者が終了した行を回収する。 */
    @Scheduled(fixedDelayString = "${accountbook.replica-close.retire-delay-ms:60000}")
    public void retireExpired() {
        if (enabled()) {
            jdbc.update("""
                    DELETE FROM account_book_replica_close_check WHERE matched=TRUE
                        AND expires_at<=UTC_TIMESTAMP(6)-INTERVAL 7 DAY LIMIT 128
                    """);
        }
    }

    // 日時の正規形・認可対象を検証してから照合キーを作る。
    private boolean valid(Approval input) {
        Instant now = clock.instant();
        return input != null && VERSION.equals(input.version()) && generation.equals(input.generation())
                && input.bookId() > 0 && input.ticket() != null && input.requestedAtUtc() != null
                && input.expiresAtUtc() != null && input.expiresAtUtc().getNano() % 1_000 == 0
                && !input.requestedAtUtc().isAfter(now.plusSeconds(30))
                && input.expiresAtUtc().isAfter(now.minusSeconds(604800))
                && !input.expiresAtUtc().isAfter(now.plusSeconds(86400))
                && input.expectedTag() != null && input.expectedTag().matches("[0-9a-f]{64}");
    }

    // 現在の所有・非表示・他人参照・進行中処理を確認する。履歴の単独所有は仮定しない。
    private boolean safeBook(long owner, long book) {
        Boolean safe = jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM account_book WHERE id=? AND user_id=? AND deleted=TRUE)
                    AND NOT EXISTS(SELECT 1 FROM account_book_member WHERE account_book_id=? AND user_id<>?)
                    AND NOT EXISTS(SELECT 1 FROM account_book_invitation WHERE account_book_id=?
                        AND (inviter_user_id<>? OR invitee_user_id<>?))
                    AND NOT EXISTS(SELECT 1 FROM receipt_batch_registration WHERE account_book_id=? AND user_id<>?)
                    AND NOT EXISTS(SELECT 1 FROM account_book_spending_analysis WHERE account_book_id=? AND created_by<>?)
                    AND NOT EXISTS(SELECT 1 FROM account_book_spending_analysis_job WHERE account_book_id=?
                        AND (requested_by<>? OR status IN ('RUNNING','CANCELING','QUEUED')
                            OR lease_until>UTC_TIMESTAMP(6)))
                """, Boolean.class, book, owner, book, owner, book, owner, owner,
                book, owner, book, owner, book, owner);
        return Boolean.TRUE.equals(safe);
    }

    private boolean enabled() {
        return writer && seal.length == 32 && signer != null;
    }

    // 既存 V6 の確定 CLOSE と同じ永続結果にだけ署名する。中継 Core は署名鍵を持たない。
    private String attest(Receipt raw) {
        String message = "replica-close-ack-v1:" + raw.generation() + ":" + raw.operationId() + ":" + raw.userId()
                + ":" + raw.bookId() + ":" + raw.ticket() + ":" + stamp(raw.requestedAtUtc())
                + ":" + stamp(raw.expiresAtUtc()) + ":" + stamp(raw.completedAtUtc()) + "\n";
        try {
            Signature signature = Signature.getInstance("Ed25519");
            signature.initSign(signer);
            signature.update(message.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(signature.sign());
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException("Replica attestation unavailable", unavailable);
        }
    }

    private static String stamp(Instant instant) {
        return instant.getEpochSecond() + "." + instant.getNano();
    }

    private static PrivateKey signer(String encoded) {
        try {
            var spec = new PKCS8EncodedKeySpec(Base64.getDecoder().decode(encoded));
            return KeyFactory.getInstance("Ed25519").generatePrivate(spec);
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Invalid replica-close signing key");
        }
    }

    private static LocalDateTime utc(Instant value) {
        return LocalDateTime.ofInstant(value, ZoneOffset.UTC);
    }

    /** 旧保管管理者が同じ操作に限り承認した比較入力。 */
    public record Approval(String version, String generation, long bookId, UUID ticket,
            Instant requestedAtUtc, Instant expiresAtUtc, String expectedTag) {}

    /** 完了済みの CLOSE の比較 ACK。業務行、比較タグ、過去の帰属は含まない。 */
    public record Receipt(String version, String generation, UUID operationId, long userId, long bookId,
            UUID ticket, Instant requestedAtUtc, Instant expiresAtUtc, Instant completedAtUtc, String attestation) {}

    private record Pending(long book, UUID ticket, Instant expires, byte[] expected, String requested, String generation) {}
}
