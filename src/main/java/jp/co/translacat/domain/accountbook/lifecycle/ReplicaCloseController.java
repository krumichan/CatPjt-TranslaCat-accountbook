package jp.co.translacat.domain.accountbook.lifecycle;

import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 既存 V6 の消去 API と区別した、時限付き複製比較の内部窓口。 */
@RestController
@RequestMapping("/internal/v1/accountbook/account-deletions/{userId}/{operationId}/replica-close")
public class ReplicaCloseController {
    private static final String KEY = "X-Accountbook-Replica-Key";
    private final ReplicaCloseCheck check;

    public ReplicaCloseController(ReplicaCloseCheck check) {
        this.check = check;
    }

    /** 比較を認可する。アカウント消去や帳簿閉鎖を開始しない。 */
    @PostMapping
    public ResponseEntity<Void> approve(@PathVariable long userId, @PathVariable UUID operationId,
            @RequestHeader(value = KEY, required = false) String supplied, @RequestBody ReplicaCloseCheck.Approval input) {
        if (!check.authorized(supplied)) {
            return ResponseEntity.notFound().build();
        }
        return check.approve(userId, operationId, input) ? ResponseEntity.noContent().build()
                : ResponseEntity.status(HttpStatus.CONFLICT).build();
    }

    /** 一致してコミット済みの同一 CLOSE だけを返す。キャッシュによる期限越えの再利用を許さない。 */
    @GetMapping("/{bookId}/{ticket}")
    public ResponseEntity<ReplicaCloseCheck.Receipt> receipt(@PathVariable long userId,
            @PathVariable UUID operationId, @PathVariable long bookId, @PathVariable UUID ticket,
            @RequestHeader(value = KEY, required = false) String supplied) {
        if (!check.authorized(supplied)) {
            return ResponseEntity.notFound().build();
        }
        var result = check.receipt(userId, operationId, bookId, ticket);
        return result == null ? ResponseEntity.notFound().build()
                : ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore()).body(result);
    }
}
