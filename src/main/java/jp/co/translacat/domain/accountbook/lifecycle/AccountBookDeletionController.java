package jp.co.translacat.domain.accountbook.lifecycle;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.UUID;
import jp.co.translacat.domain.accountbook.lifecycle.AccountBookDeletionService.Request;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/** Core 専用の削除要求と、永続化済みの状態の照会を受け付ける。 */
@RestController
@RequestMapping("/internal/v1/accountbook/account-deletions")
public class AccountBookDeletionController {
    private static final String VERSION = "accountbook-account-deletion-v1";
    private static final String KEY = "X-API-KEY";
    private final AccountBookDeletionService deletion;
    private final byte[] key;
    private final boolean writeEnabled;

    /** Core からの方向専用キーと現在の writer 設定でエンドポイントを構成する。 */
    public AccountBookDeletionController(AccountBookDeletionService deletion,
            @Value("${accountbook.core.deletion-api-key:}") String key,
            @Value("${accountbook.write-enabled:false}") boolean writeEnabled) {
        this.deletion = deletion;
        this.key = key.getBytes(StandardCharsets.UTF_8);
        this.writeEnabled = writeEnabled;
    }

    /**
     * Core が専用キーで削除 API の版と稼働可否を取得する。
     * 認証失敗は 403。書き込みが無効か依存が未準備なら ready=false を添えた 503 を返す。
     */
    @GetMapping("/capability")
    public ResponseEntity<?> capability(@RequestHeader(value = KEY, required = false) String supplied) {
        if (!authorized(supplied)) {
            return error(HttpStatus.FORBIDDEN, "ACCOUNTBOOK_DELETION_FORBIDDEN");
        }

        // キーを照合してから依存の準備状況を調べ、認証されていない呼び出しには設定を公開しない。
        boolean ready = writeEnabled && deletion.ready();
        HttpStatus status = ready ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE;
        return ResponseEntity.status(status).body(Map.of("version", VERSION, "ready", ready));
    }

    /**
     * Core の許可された要求でアカウントの削除を開始または再開し、現在の状態を返す。
     * 同じ操作 ID と要求の再送を許可する。入力不正は 400、準備不足は 503、既存操作との整合性を確認できなければ 409。
     */
    @PostMapping("/{userId}")
    public ResponseEntity<?> request(@PathVariable long userId,
            @RequestHeader(value = KEY, required = false) String supplied, @RequestBody Request input) {
        // 入力内容を評価する前に Core を認証し、書き込み可能な状態でのみ削除サービスへ進む。
        ResponseEntity<?> denial = check(supplied, true);
        if (denial != null) {
            return denial;
        }

        // キーの照合とは別に操作 ID と日時を確認し、追跡できない要求を処理へ渡さない。
        if (userId <= 0
                || input.operationId() == null
                || input.requestedAtUtc() == null
                || (input.auditIdentity() != null && input.auditIdentity().length() > 320)) {
            return error(HttpStatus.BAD_REQUEST, "INVALID_ACCOUNTBOOK_DELETION");
        }

        try {
            return ResponseEntity.ok(deletion.request(userId, input));
        } catch (AccountBookDeletionService.Conflict conflict) {
            return error(HttpStatus.CONFLICT, "ACCOUNTBOOK_DELETION_CONFLICT");
        }
    }

    /**
     * Core の専用キーで利用者 ID と操作 ID に対応する削除の状態を返す。
     * 書き込みを進めず、操作が存在しない場合は 404、依存が未準備なら 503 を返す。
     */
    @GetMapping("/{userId}/{operationId}")
    public ResponseEntity<?> status(@PathVariable long userId, @PathVariable UUID operationId,
            @RequestHeader(value = KEY, required = false) String supplied) {
        ResponseEntity<?> denial = check(supplied, false);
        if (denial != null) {
            return denial;
        }
        if (userId <= 0) {
            return error(HttpStatus.BAD_REQUEST, "INVALID_ACCOUNTBOOK_DELETION");
        }

        // 認証と利用者 ID を確認した後、操作の状態だけを問い合わせる。
        var result = deletion.status(userId, operationId);
        return result == null ? error(HttpStatus.NOT_FOUND, "ACCOUNTBOOK_DELETION_NOT_FOUND")
                : ResponseEntity.ok(result);
    }

    /**
     * Core の専用キーで完了済みの保管判断を一度取得する。判断がない旧操作は 404 を返す。
     * 書き込みを停止した状態でも確認できる。
     */
    @GetMapping("/{userId}/{operationId}/archive-disposition")
    public ResponseEntity<?> archiveDisposition(@PathVariable long userId, @PathVariable UUID operationId,
            @RequestHeader(value = KEY, required = false) String supplied) {
        ResponseEntity<?> denial = check(supplied, false);
        if (denial != null) {
            return denial;
        }
        if (userId <= 0) {
            return error(HttpStatus.BAD_REQUEST, "INVALID_ACCOUNTBOOK_DELETION");
        }

        // 現行 ACK とは別の証跡を読み、共有口座の情報は認証済み Core にのみ返す。
        var result = deletion.archiveDisposition(userId, operationId);
        return result == null ? error(HttpStatus.NOT_FOUND, "ACCOUNTBOOK_ARCHIVE_DISPOSITION_NOT_FOUND")
                : ResponseEntity.ok().header("Cache-Control", "no-store").body(result);
    }

    /** 不正な UUID や日時は Core が再送内容を修正できるように 400 で返す。 */
    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    public ResponseEntity<?> malformed() {
        return error(HttpStatus.BAD_REQUEST, "INVALID_ACCOUNTBOOK_DELETION");
    }

    private ResponseEntity<?> check(String supplied, boolean needsWriter) {
        if (!authorized(supplied)) {
            return error(HttpStatus.FORBIDDEN, "ACCOUNTBOOK_DELETION_FORBIDDEN");
        }
        return (!needsWriter || writeEnabled) && deletion.ready() ? null
                : error(HttpStatus.SERVICE_UNAVAILABLE, "ACCOUNTBOOK_DELETION_NOT_READY");
    }

    // Core の発信キーを公開セッションやモデル用キーで代用できない。
    private boolean authorized(String supplied) {
        return key.length >= 32 && supplied != null
                && MessageDigest.isEqual(key, supplied.getBytes(StandardCharsets.UTF_8));
    }

    private static ResponseEntity<Map<String, String>> error(HttpStatus status, String code) {
        return ResponseEntity.status(status).body(Map.of("code", code));
    }

}
