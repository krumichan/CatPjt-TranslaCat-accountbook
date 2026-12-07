package jp.co.translacat.domain.accountbook.transaction.receipt.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.transaction.dto.AccountBookTransactionResponseDto;
import jp.co.translacat.domain.accountbook.transaction.receipt.dto.ReceiptBatchRequestDto;
import jp.co.translacat.domain.accountbook.transaction.receipt.dto.ReceiptConversionRequestDto;
import jp.co.translacat.domain.accountbook.transaction.receipt.dto.ReceiptConversionResponseDto;
import jp.co.translacat.domain.accountbook.transaction.receipt.exception.ReceiptRegistrationException;
import jp.co.translacat.domain.accountbook.transaction.receipt.repository.ReceiptBatchRegistrationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.util.List;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class ReceiptBatchService {
    private final AccountBookAccessService access;
    private final ReceiptConversionService conversions;
    private final ReceiptBatchRegistrationExecutor executor;
    private final ReceiptBatchRegistrationRepository registrations;
    private final ReceiptBatchFingerprint fingerprint;
    private final ObjectMapper objectMapper;
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{8,100}");

    /** アカウント削除と競合しない範囲で、請求事実から見積もりを計算する。 */
    @Transactional
    public ReceiptConversionResponseDto recalculate(Long bookId, Long userId, ReceiptConversionRequestDto request) {
        var book = access.getAccessibleAccountBook(bookId, userId);
        // 帳簿の通貨を調べたうえで精算額を確定する。要確認の決定には見積もり用の金額を渡さない。
        var amountDecision = ReceiptAmountPolicy.decide(
                request.purchaseTotal() != null ? request.purchaseTotal() : request.originalAmount(),
                request.paymentBreakdown(), request.cashTendered(), request.change());
        return conversions.convert(amountDecision.ready() ? amountDecision.bookAmount() : null,
                request.originalCurrencyCode(), request.transactionDate(), book.getCurrency(), bookId,
                amountDecision.fingerprint());
    }

    /**
     * 有効な冪等キーを受け取り、取引の一括登録結果を返す。
     * 同じ帳簿・利用者・キーが競合した場合は、同じ内容で確定済みの結果だけを再送する。
     */
    public List<AccountBookTransactionResponseDto> register(
            Long bookId, Long userId, String idempotencyKey, ReceiptBatchRequestDto request) {
        if (idempotencyKey == null || !IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
            throw ReceiptRegistrationException.invalidKey();
        }

        // 処理前の要求に同じ指紋を使い、新規登録の競合と異なる入力の再利用を区別する。
        String payloadFingerprint = fingerprint.create(request);
        try {
            return executor.execute(bookId, userId, idempotencyKey, payloadFingerprint, request);
        } catch (DataIntegrityViolationException duplicate) {
            // 削除開始後に既存スナップショットを再送しない。
            access.validateAccessible(bookId, userId);
            var existing = registrations.findByAccountBookIdAndUserIdAndIdempotencyKey(bookId, userId, idempotencyKey)
                                   .orElseThrow(() -> duplicate);

            // 競合の行を確認した後、指紋と確定済みレスポンスが揃った場合にのみ再送する。
            if (!payloadFingerprint.equals(existing.getPayloadFingerprint())) {
                throw ReceiptRegistrationException.idempotencyConflict();
            }
            if (existing.getResponseJson() == null) {
                throw new IllegalStateException("The idempotent receipt result is incomplete.");
            }

            try {
                return objectMapper.readValue(
                        existing.getResponseJson(), new TypeReference<List<AccountBookTransactionResponseDto>>() {});
            } catch (IOException e) {
                throw new IllegalStateException("Failed to restore the receipt batch response.", e);
            }
        }
    }
}
