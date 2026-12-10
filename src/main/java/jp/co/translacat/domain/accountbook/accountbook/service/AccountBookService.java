package jp.co.translacat.domain.accountbook.accountbook.service;

import jp.co.translacat.domain.accountbook.accountbook.dto.AccountBookCreateRequestDto;
import jp.co.translacat.domain.accountbook.accountbook.dto.AccountBookResponseDto;
import jp.co.translacat.domain.accountbook.accountbook.dto.AccountBookSearchRequestDto;
import jp.co.translacat.domain.accountbook.accountbook.dto.AccountBookUpdateRequestDto;
import jp.co.translacat.domain.accountbook.accountbook.entity.AccountBook;
import jp.co.translacat.domain.accountbook.accountbook.exception.AccountBookNotFoundException;
import jp.co.translacat.domain.accountbook.accountbook.repository.AccountBookRepository;
import jp.co.translacat.domain.accountbook.lifecycle.AccountBookWriteGuard;
import jp.co.translacat.domain.accountbook.member.entity.AccountBookMember;
import jp.co.translacat.domain.accountbook.member.enums.AccountBookMemberRole;
import jp.co.translacat.domain.accountbook.member.repository.AccountBookMemberRepository;
import jp.co.translacat.domain.currency.entity.Currency;
import jp.co.translacat.domain.currency.service.CurrencyService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AccountBookService {
    private final AccountBookRepository accountBookRepository;
    private final AccountBookWriteGuard writeGuard;
    private final CurrencyService currencyService;
    private final AccountBookMemberRepository accountBookMemberRepository;
    private final AccountBookAccessService accountBookAccessService;

    /**
     * 書き込み可能な利用者に有効通貨の帳簿を作成し、所有者権限付きのビューを返す。帳簿と会員行は同じトランザクションで保存する。
     */
    @Transactional
    public AccountBookResponseDto register(Long userId, AccountBookCreateRequestDto dto) {
        // 帳簿がまだ存在しない段階でも、アカウントの削除開始との競合を防ぐ。
        writeGuard.lockWritableAccounts(userId);
        Currency currency = currencyService.getEnabledCurrencyByCode(dto.currencyCode());

        AccountBook accountBook = AccountBook.create(userId, currency, dto.name(), dto.category());

        AccountBook savedAccountBook = accountBookRepository.save(accountBook);

        // 発行された帳簿 ID に所有者を登録してから応答する。帳簿だけを公開しない。
        accountBookMemberRepository.save(AccountBookMember.createOwner(savedAccountBook, userId));

        return AccountBookResponseDto.from(savedAccountBook, AccountBookMemberRole.OWNER);
    }

    /**
     * 会員かどうかを確認してから、指定した帳簿とその利用者の役割を返す。存在せず、またはアクセスできない帳簿の情報は返さない。
     */
    @Transactional(readOnly = true)
    public AccountBookResponseDto get(Long userId, Long accountBookId) {
        AccountBook accountBook = accountBookAccessService.getAccessibleAccountBook(accountBookId, userId);

        return AccountBookResponseDto.from(accountBook, getMyRole(accountBookId, userId));
    }

    /**
     * 利用者のアカウント状態を確かめてから、検索条件に一致する帳簿の公開ビューを返す。
     */
    public List<AccountBookResponseDto> list(Long userId, AccountBookSearchRequestDto searchDto) {
        writeGuard.checkAccount(userId);
        return accountBookRepository.search(userId, searchDto);
    }

    /**
     * 対象帳簿の所有者だけが名前・説明・分類を更新できる。成功時は既存会員の役割を含む更新後ビューを返す。
     */
    @Transactional
    public AccountBookResponseDto updateAccountBook(
            Long accountBookId, AccountBookUpdateRequestDto request, Long userId) {
        AccountBookMember member =
                accountBookMemberRepository.findByAccountBook_IdAndUserIdAndDeletedFalse(accountBookId, userId)
                        .orElseThrow(AccountBookNotFoundException::new);

        AccountBook accountBook = accountBookAccessService.getOwnerAccountBook(accountBookId, userId);

        // 会員行を取得し、所有者として対象を取得した後で更新する。権限確認の失敗で途中の変更を残さない。
        accountBook.update(request.name(), request.description(), request.category());

        return AccountBookResponseDto.from(accountBook, member.getRole());
    }

    /**
     * 所有者の帳簿を論理削除する。所有者として取得できた場合のみ状態を変更し、成功時は true を返す。
     */
    @Transactional
    public boolean deleteAccountBook(Long accountBookId, Long userId) {
        AccountBook accountBook = accountBookAccessService.getOwnerAccountBook(accountBookId, userId);

        accountBook.softDelete();

        return true;
    }

    // 有効な会員行から利用者の役割を返す。対応する行が無い場合は帳簿未検出として扱う。
    private AccountBookMemberRole getMyRole(Long accountBookId, Long userId) {
        return accountBookMemberRepository.findByAccountBook_IdAndUserIdAndDeletedFalse(accountBookId, userId)
                .map(AccountBookMember::getRole)
                .orElseThrow(AccountBookNotFoundException::new);
    }
}
