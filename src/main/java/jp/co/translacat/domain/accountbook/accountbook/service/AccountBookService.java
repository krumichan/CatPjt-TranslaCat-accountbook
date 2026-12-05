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

    @Transactional
    public AccountBookResponseDto register(Long userId, AccountBookCreateRequestDto dto) {
        // 帳簿がまだ存在しない段階でも、アカウントの削除開始との競合を防ぐ。
        writeGuard.lockWritableAccounts(userId);
        Currency currency = currencyService.getEnabledCurrencyByCode(dto.currencyCode());

        AccountBook accountBook = AccountBook.create(userId, currency, dto.name(), dto.category());

        AccountBook savedAccountBook = accountBookRepository.save(accountBook);

        accountBookMemberRepository.save(AccountBookMember.createOwner(savedAccountBook, userId));

        return AccountBookResponseDto.from(savedAccountBook, AccountBookMemberRole.OWNER);
    }

    @Transactional(readOnly = true)
    public AccountBookResponseDto get(Long userId, Long accountBookId) {
        AccountBook accountBook = accountBookAccessService.getAccessibleAccountBook(accountBookId, userId);

        return AccountBookResponseDto.from(accountBook, getMyRole(accountBookId, userId));
    }

    public List<AccountBookResponseDto> list(Long userId, AccountBookSearchRequestDto searchDto) {
        writeGuard.checkAccount(userId);
        return accountBookRepository.search(userId, searchDto);
    }

    @Transactional
    public AccountBookResponseDto updateAccountBook(
            Long accountBookId, AccountBookUpdateRequestDto request, Long userId) {
        AccountBookMember member =
                accountBookMemberRepository.findByAccountBook_IdAndUserIdAndDeletedFalse(accountBookId, userId)
                        .orElseThrow(AccountBookNotFoundException::new);

        AccountBook accountBook = accountBookAccessService.getOwnerAccountBook(accountBookId, userId);

        accountBook.update(request.name(), request.description(), request.category());

        return AccountBookResponseDto.from(accountBook, member.getRole());
    }

    @Transactional
    public boolean deleteAccountBook(Long accountBookId, Long userId) {
        AccountBook accountBook = accountBookAccessService.getOwnerAccountBook(accountBookId, userId);

        accountBook.softDelete();

        return true;
    }

    private AccountBookMemberRole getMyRole(Long accountBookId, Long userId) {
        return accountBookMemberRepository.findByAccountBook_IdAndUserIdAndDeletedFalse(accountBookId, userId)
                .map(AccountBookMember::getRole)
                .orElseThrow(AccountBookNotFoundException::new);
    }
}
