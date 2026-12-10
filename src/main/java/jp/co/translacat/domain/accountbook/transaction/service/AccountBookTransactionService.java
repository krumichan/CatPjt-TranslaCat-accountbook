package jp.co.translacat.domain.accountbook.transaction.service;

import jp.co.translacat.domain.accountbook.accountbook.entity.AccountBook;
import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.category.entity.AccountBookCategory;
import jp.co.translacat.domain.accountbook.category.service.AccountBookCategoryService;
import jp.co.translacat.domain.accountbook.transaction.dto.*;
import jp.co.translacat.domain.accountbook.transaction.entity.AccountBookTransaction;
import jp.co.translacat.domain.accountbook.transaction.repository.AccountBookTransactionRepository;
import jp.co.translacat.global.utils.PagingUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.web.PagedModel;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AccountBookTransactionService {
    private final AccountBookAccessService accountBookAccessService;
    private final AccountBookTransactionRepository accountBookTransactionRepository;
    private final AccountBookCategoryService accountBookCategoryService;

    /**
     * 指定帳簿にアクセスできる利用者に、フィルターとページを適用した取引一覧および帳簿通貨の表示名を返す。
     */
    public AccountBookTransactionListResponseDto getTransactions(
            Long accountBookId, AccountBookTransactionRequestDto request, Long userId) {
        AccountBook accountBook = accountBookAccessService.getAccessibleAccountBook(accountBookId, userId);

        // 帳簿にアクセスできることを確認してから、要求された条件で取引を検索する。
        Page<AccountBookTransactionResponseDto> page =
                accountBookTransactionRepository.findAllWithPage(accountBookId, request);

        PagedModel<AccountBookTransactionResponseDto> pagedModel = PagingUtil.toPagedModel(page);

        return new AccountBookTransactionListResponseDto(pagedModel, accountBook.getCurrency().getName());
    }

    /**
     * 会員として書き込める帳簿に明細を作成し、保存した明細を返す。
     * 明細に必要な分類は再利用または同じトランザクション内で作成し、金額は帳簿通貨で検証する。
     */
    @Transactional
    public AccountBookTransactionResponseDto createTransaction(
            Long accountBookId, AccountBookTransactionCreateRequestDto request, Long userId) {
        AccountBook accountBook = accountBookAccessService.getAccessibleAccountBook(accountBookId, userId);

        // 先に分類を確定し、明細に正規化済みの分類名を保存する。
        AccountBookCategory category =
                accountBookCategoryService.findOrCreateCategory(accountBookId, request.category());

        AccountBookTransaction transaction =
                AccountBookTransaction.create(accountBook, request.type(), request.amount(), request.title(),
                        request.storeName(), category.getName(), request.transactionDate(), request.memo());

        AccountBookTransaction savedTransaction = accountBookTransactionRepository.save(transaction);

        return AccountBookTransactionResponseDto.from(savedTransaction);
    }

    /**
     * 指定帳簿の明細に変更を反映し、更新後の応答値を返す。
     * 利用者に帳簿へのアクセスがなく、または明細がその帳簿内に見つからない場合は更新しない。
     */
    @Transactional
    public AccountBookTransactionResponseDto updateTransaction(
            Long accountBookId, Long transactionId, AccountBookTransactionUpdateRequestDto request, Long userId) {
        accountBookAccessService.validateAccessible(accountBookId, userId);

        AccountBookTransaction transaction =
                accountBookTransactionRepository.findByIdAndAccountBookId(transactionId, accountBookId)
                        .orElseThrow(() -> new IllegalArgumentException("Transaction not found."));

        // 対象の明細を特定してから分類を再利用または作成し、存在しない明細の更新で分類を残さない。
        AccountBookCategory category =
                accountBookCategoryService.findOrCreateCategory(accountBookId, request.category());

        transaction.update(request.type(), request.amount(), request.title(), request.storeName(), category.getName(),
                request.transactionDate(), request.memo());

        return AccountBookTransactionResponseDto.from(transaction);
    }

    /**
     * 書き込み可能な帳簿内の指定明細を削除し、成功時は true を返す。
     * 明細がほかの帳簿にある場合も、指定帳簿で見つからない場合と同様に例外を返す。
     */
    @Transactional
    public boolean deleteTransaction(Long accountBookId, Long transactionId, Long userId) {
        accountBookAccessService.validateAccessible(accountBookId, userId);

        AccountBookTransaction transaction =
                accountBookTransactionRepository.findByIdAndAccountBookId(transactionId, accountBookId)
                        .orElseThrow(() -> new IllegalArgumentException("Transaction not found."));

        // 帳簿と取引の組を先に照会した結果だけを削除し、他の帳簿の明細へ操作を広げない。
        accountBookTransactionRepository.delete(transaction);

        return true;
    }
}