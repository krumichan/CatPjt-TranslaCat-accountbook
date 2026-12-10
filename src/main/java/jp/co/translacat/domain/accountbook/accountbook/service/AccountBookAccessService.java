package jp.co.translacat.domain.accountbook.accountbook.service;

import jp.co.translacat.domain.accountbook.accountbook.entity.AccountBook;
import jp.co.translacat.domain.accountbook.accountbook.exception.AccountBookNotFoundException;
import jp.co.translacat.domain.accountbook.accountbook.repository.AccountBookRepository;
import jp.co.translacat.domain.accountbook.lifecycle.AccountBookWriteGuard;
import jp.co.translacat.domain.accountbook.member.enums.AccountBookMemberRole;
import jp.co.translacat.domain.accountbook.member.repository.AccountBookMemberRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AccountBookAccessService {
    private final AccountBookRepository accountBookRepository;
    private final AccountBookMemberRepository accountBookMemberRepository;
    private final AccountBookWriteGuard writeGuard;

    /** 業務上削除されていない帳簿を取得する。会員の検証が不要な内部手続きに限る。 */
    public AccountBook getActiveAccountBook(Long accountBookId) {
        writeGuard.checkBook(accountBookId);
        return accountBookRepository.findByIdAndDeletedFalse(accountBookId)
                .orElseThrow(AccountBookNotFoundException::new);
    }

    /** 既存の有効な会員だけに帳簿を返し、未登録の帳簿と非会員を外部から区別できなくする。 */
    public AccountBook getAccessibleAccountBook(Long accountBookId, Long userId) {
        // アカウントを先に確認してから帳簿をロックし、所属と所有者の確認を後に行う。
        writeGuard.checkAccount(userId);
        if (!accountBookMemberRepository.existsByAccountBook_IdAndUserIdAndDeletedFalse(accountBookId, userId)) {
            throw new AccountBookNotFoundException();
        }
        AccountBook accountBook = getActiveAccountBook(accountBookId);

        boolean accessible =
                accountBookMemberRepository.existsByAccountBook_IdAndUserIdAndDeletedFalse(accountBookId, userId);

        if (!accessible) {
            throw new AccountBookNotFoundException();
        }

        return accountBook;
    }

    /** 所有者に限られる設定・招待変更の前に、会員行と OWNER 権限を確認する。 */
    public AccountBook getOwnerAccountBook(Long accountBookId, Long userId) {
        AccountBook accountBook = getAccessibleAccountBook(accountBookId, userId);

        boolean owner = accountBookMemberRepository.existsByAccountBook_IdAndUserIdAndRoleAndDeletedFalse(
                accountBookId, userId, AccountBookMemberRole.OWNER);

        if (!owner) {
            throw new IllegalArgumentException("가계부에 대한 권한이 없습니다.");
        }

        return accountBook;
    }

    /** 招待先を照会する前の所有者確認。変更前にはロック下でもう一度確認する。 */
    public void checkOwnerForAccountLookup(Long accountBookId, Long userId) {
        // 帳簿が存在しない場合と会員ではない場合を同じ結果にしてから、所有者かを確認する。
        if (accountBookRepository.findByIdAndDeletedFalse(accountBookId).isEmpty()
                || !accountBookMemberRepository.existsByAccountBook_IdAndUserIdAndDeletedFalse(accountBookId, userId)) {
            throw new AccountBookNotFoundException();
        }

        // 招待候補の検索だけを許可する。実際の変更ではトランザクションで状態を再確認する。
        if (!accountBookMemberRepository.existsByAccountBook_IdAndUserIdAndRoleAndDeletedFalse(
                        accountBookId, userId, AccountBookMemberRole.OWNER)) {
            throw new IllegalArgumentException("가계부에 대한 권한이 없습니다.");
        }
    }

    /** 帳簿の取得を必要としない処理で会員権限だけを確認する。 */
    public void validateAccessible(Long accountBookId, Long userId) {
        getAccessibleAccountBook(accountBookId, userId);
    }
}
