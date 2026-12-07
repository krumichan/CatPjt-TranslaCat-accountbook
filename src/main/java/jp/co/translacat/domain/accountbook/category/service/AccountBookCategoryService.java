package jp.co.translacat.domain.accountbook.category.service;

import jp.co.translacat.domain.accountbook.accountbook.entity.AccountBook;
import jp.co.translacat.domain.accountbook.accountbook.repository.AccountBookRepository;
import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.category.dto.AccountBookCategoryRequestDto;
import jp.co.translacat.domain.accountbook.category.dto.AccountBookCategoryResponseDto;
import jp.co.translacat.domain.accountbook.category.entity.AccountBookCategory;
import jp.co.translacat.domain.accountbook.category.repository.AccountBookCategoryRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AccountBookCategoryService {
    private final AccountBookRepository accountBookRepository;
    private final AccountBookCategoryRepository accountBookCategoryRepository;

    private final AccountBookAccessService accountBookAccessService;

    public List<AccountBookCategoryResponseDto> getCategories(Long accountBookId, Long userId) {
        accountBookAccessService.validateAccessible(accountBookId, userId);

        return accountBookCategoryRepository
                .findByAccountBookIdAndActiveTrueOrderByDisplayOrderAscNameAsc(accountBookId)
                .stream()
                .map(AccountBookCategoryResponseDto::from)
                .toList();
    }

    /**
     * 帳簿にアクセスできる利用者の分類を追加し、保存した分類を返す。
     * 空の名称や正規化後の同名分類は拒否する。表示順は現在の有効な分類の末尾に割り当てる。
     */
    @Transactional
    public AccountBookCategoryResponseDto createCategory(
            Long accountBookId, AccountBookCategoryRequestDto request, Long userId) {
        AccountBook accountBook = accountBookAccessService.getAccessibleAccountBook(accountBookId, userId);

        // 照合の前に名前を正規化し、空白の違いだけで別の分類を作らない。
        String name = normalizeName(request.name());

        accountBookCategoryRepository.findByAccountBookIdAndName(accountBookId, name).ifPresent(category -> {
            throw new IllegalArgumentException("Category already exists.");
        });

        // 同名がないことを確認した後、新しい行に必要な表示順を求める。
        Integer nextDisplayOrder = getNextDisplayOrder(accountBookId);

        AccountBookCategory category = AccountBookCategory.create(accountBook, name, nextDisplayOrder);

        return AccountBookCategoryResponseDto.from(accountBookCategoryRepository.save(category));
    }

    /**
     * すでに書き込み可能と確認した帳簿で、正規化した名称の分類を再利用する。
     * 既存分類が無効なら再び有効にし、存在しない場合だけ末尾の表示順で作成する。
     */
    @Transactional
    public AccountBookCategory findOrCreateCategory(Long accountBookId, String categoryName) {
        AccountBook accountBook = getAccountBook(accountBookId);
        String normalizedName = normalizeName(categoryName);

        // 既存分類を優先して取引や固定費の参照が同じ ID を使い続けるようにする。
        return accountBookCategoryRepository.findByAccountBookIdAndName(accountBookId, normalizedName)
                .map(category -> {
                    if (!Boolean.TRUE.equals(category.getActive())) {
                        category.activate();
                    }

                    return category;
                })
                .orElseGet(() -> accountBookCategoryRepository.save(AccountBookCategory.create(
                        accountBook, normalizedName, getNextDisplayOrder(accountBookId))));
    }

    private AccountBook getAccountBook(Long accountBookId) {
        return accountBookRepository.findById(accountBookId)
                .orElseThrow(() -> new IllegalArgumentException("Account book not found."));
    }

    private Integer getNextDisplayOrder(Long accountBookId) {
        return accountBookCategoryRepository
                .findByAccountBookIdAndActiveTrueOrderByDisplayOrderAscNameAsc(accountBookId)
                .stream()
                .map(AccountBookCategory::getDisplayOrder)
                .max(Integer::compareTo)
                .map(order -> order + 1)
                .orElse(1);
    }

    private String normalizeName(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Category name is required.");
        }

        return name.trim();
    }
}