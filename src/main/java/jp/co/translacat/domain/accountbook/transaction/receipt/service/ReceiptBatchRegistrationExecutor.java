package jp.co.translacat.domain.accountbook.transaction.receipt.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.category.service.AccountBookCategoryService;
import jp.co.translacat.domain.accountbook.transaction.dto.AccountBookTransactionResponseDto;
import jp.co.translacat.domain.accountbook.transaction.receipt.dto.ReceiptBatchRequestDto;
import jp.co.translacat.domain.accountbook.transaction.receipt.dto.ReceiptCandidateRequestDto;
import jp.co.translacat.domain.accountbook.transaction.receipt.dto.ReceiptPaymentItemDto;
import jp.co.translacat.domain.accountbook.transaction.entity.AccountBookTransaction;
import jp.co.translacat.domain.accountbook.transaction.receipt.entity.ReceiptBatchRegistration;
import jp.co.translacat.domain.accountbook.transaction.enums.AccountBookTransactionType;
import jp.co.translacat.domain.accountbook.transaction.receipt.exception.ReceiptRegistrationException;
import jp.co.translacat.domain.accountbook.transaction.repository.AccountBookTransactionRepository;
import jp.co.translacat.domain.accountbook.transaction.receipt.repository.ReceiptBatchRegistrationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
@RequiredArgsConstructor
public class ReceiptBatchRegistrationExecutor {
    private final AccountBookAccessService access;
    private final AccountBookCategoryService categories;
    private final AccountBookTransactionRepository transactions;
    private final ReceiptConversionService conversions;
    private final ReceiptBatchRegistrationRepository registrations;
    private final ObjectMapper objectMapper;

    /**
     * 取引明細、必要なカテゴリ、再送用の確定結果をまとめて保存する。
     * 明細の検証またはレスポンスのシリアライズが一つでも失敗すると、予約したキーもロールバックする。
     */
    @Transactional
    public List<AccountBookTransactionResponseDto> execute(
            Long bookId, Long userId, String idempotencyKey, String fingerprint, ReceiptBatchRequestDto request) {
        // 対象帳簿へのアクセスと一括件数を検証してから、登録キーを予約する。
        var book = access.getAccessibleAccountBook(bookId, userId);
        if (request.receipts() == null || request.receipts().isEmpty() || request.receipts().size() > 30) {
            throw new IllegalArgumentException("A receipt batch must contain 1 to 30 receipts.");
        }

        // 同じ帳簿・会員・キーの並行実行は DB の一意制約で競合させ、明細作成の前に確定する。
        ReceiptBatchRegistration registration =
                ReceiptBatchRegistration.claim(bookId, userId, idempotencyKey, fingerprint);
        registrations.saveAndFlush(registration);

        // クライアントの換算結果を使わず、支払内訳とレートから明細ごとに再計算する。
        Set<String> ids = new HashSet<>();
        List<AccountBookTransaction> created = new ArrayList<>();
        for (var item : request.receipts()) {
            if (item == null || item.receiptId() == null || !ids.add(item.receiptId())) {
                throw new IllegalArgumentException("Duplicate or missing receipt identifier.");
            }

            validateReviewCompletion(item);
            var amountDecision = ReceiptAmountPolicy.decide(
                    item.purchaseTotal(), item.paymentBreakdown(), item.cashTendered(), item.change());
            if (!amountDecision.ready()) {
                throw new IllegalArgumentException("Receipt amount requires review: " + amountDecision.reason());
            }
            if (item.originalAmount() != null && item.originalAmount().compareTo(amountDecision.bookAmount()) != 0) {
                throw new IllegalArgumentException("Receipt book amount does not match source facts.");
            }
            if (!ReceiptAmountPolicy.VERSION.equals(item.amountPolicyVersion()) || !"READY".equals(item.reviewStatus())
                    || !Objects.equals(item.amountReason(), amountDecision.reason())) {
                throw new IllegalArgumentException("Receipt amount decision is stale.");
            }

            // 確定した支出額で見積もりを再計算する。確認した見積もりが変わっていれば取引を作らない。
            var conversion = conversions.convert(amountDecision.bookAmount(), item.originalCurrencyCode(),
                    item.transactionDate(), book.getCurrency(), bookId, amountDecision.fingerprint());
            if (!conversion.registrable()) {
                throw new IllegalArgumentException(
                        "Receipt candidate requires review: " + conversion.conversionStatus());
            }
            if (!Objects.equals(item.conversionQuoteId(), conversion.conversionQuoteId())) {
                throw ReceiptRegistrationException.quoteChanged(item.receiptId());
            }

            // 金額と見積もりの確認が済んだ明細でのみ、カテゴリと取引を保存する。
            var category = categories.findOrCreateCategory(bookId, item.categoryName());
            var transaction = AccountBookTransaction.create(book, AccountBookTransactionType.EXPENSE,
                    conversion.convertedAmount(), item.title(), item.storeName(), category.getName(),
                    item.transactionDate(), item.memo());
            transaction.recordReceiptConversion(conversion);
            transaction.recordReceiptFacts(amountDecision.purchaseTotal(), amountDecision.bookAmount(),
                    writePayments(amountDecision.payments()), amountDecision.cashTendered(), amountDecision.change(),
                    amountDecision.policyVersion(), amountDecision.reason(), amountDecision.status(), item.branchName(),
                    item.sourceImageId(), item.analysisRevision(), item.transactionTime());
            created.add(transactions.save(transaction));
        }
        // 永続化の制約違反を先に判定し、作成した ID を含む結果を同じコミットに保存する。
        transactions.flush();
        List<AccountBookTransactionResponseDto> result =
                created.stream().map(AccountBookTransactionResponseDto::from).toList();
        try {
            registration.complete(objectMapper.writeValueAsString(result));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to snapshot the receipt batch response.", e);
        }
        return result;
    }

    // 補助レビューを選んだ明細では、同じ編集リビジョンへの確認と画像領域が必須となる。
    private void validateReviewCompletion(ReceiptCandidateRequestDto item) {
        if (!"ASSISTED".equals(item.reviewMode()))
            return;
        if (item.draftRevision() == null || item.reviewedRevision() == null
                || !item.draftRevision().equals(item.reviewedRevision())) {
            throw new IllegalArgumentException("Review-assisted receipt changed after source confirmation.");
        }

        List<Double> region = item.sourceRegion();
        if (region == null
                || region.size() != 4
                || region.get(0) >= region.get(2)
                || region.get(1) >= region.get(3)) {
            throw new IllegalArgumentException("Review-assisted receipt requires a valid source region.");
        }
    }

    // 取引と一緒に保存する支払明細をシリアライズする。変換エラーは一括処理の失敗として伝える。
    private String writePayments(List<ReceiptPaymentItemDto> payments) {
        try {
            return objectMapper.writeValueAsString(payments);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid receipt payment breakdown.", e);
        }
    }
}
