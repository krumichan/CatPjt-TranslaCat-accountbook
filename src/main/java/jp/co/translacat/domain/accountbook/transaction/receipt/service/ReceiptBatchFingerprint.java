package jp.co.translacat.domain.accountbook.transaction.receipt.service;

import jp.co.translacat.domain.accountbook.transaction.receipt.dto.ReceiptBatchRequestDto;

import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

@Component
public class ReceiptBatchFingerprint {
    /**
     * 정규화한 일괄 영수증 요청의 SHA-256 지문을 반환한다.
     * 재시도 요청을 비교하기 위해 목록 순서와 확인 리비전·원본 영역을 포함한다. 영수증 목록이 없으면 무효 입력의 지문을 반환한다.
     */
    public String create(ReceiptBatchRequestDto request) {
        StringBuilder canonical = new StringBuilder();
        if (request == null || request.receipts() == null)
            return digest("invalid");

        // 요청의 행 수와 순서를 보존해 다른 묶음이 동일 재시도로 판단되지 않게 한다.
        canonical.append(request.receipts().size()).append('|');
        request.receipts().forEach(item -> {
            if (item == null) {
                append(canonical, null);
                return;
            }

            append(canonical, normalized(item.receiptId()));
            append(canonical, normalized(item.title()));
            append(canonical, normalized(item.storeName()));
            append(canonical, normalized(item.branchName()));
            append(canonical, normalized(item.categoryName()));
            append(canonical, normalized(item.categorySource()));
            append(canonical, normalized(item.categoryReason()));

            // 결제 근거는 소수의 표기 차이만 제거하고 항목과 순서를 유지한다.
            append(canonical,
                    item.purchaseTotal() == null ? null : item.purchaseTotal().stripTrailingZeros().toPlainString());
            if (item.paymentBreakdown() == null)
                append(canonical, null);
            else
                // 결제 항목도 기록된 순서대로 같은 필드 배열에 넣어야 지급 내역의 변경을 다른 요청으로 판정할 수 있다.
                item.paymentBreakdown().forEach(payment -> {
                    if (payment == null)
                        append(canonical, null);
                    else {
                        append(canonical, normalized(payment.paymentType()));
                        append(canonical,
                                payment.amount() == null ? null
                                                         : payment.amount().stripTrailingZeros().toPlainString());
                        append(canonical, normalized(payment.evidence()));
                        append(canonical, normalized(payment.duplicateGroup()));
                    }
                });
            append(canonical,
                    item.cashTendered() == null ? null : item.cashTendered().stripTrailingZeros().toPlainString());
            append(canonical, item.change() == null ? null : item.change().stripTrailingZeros().toPlainString());
            append(canonical,
                    item.originalAmount() == null ? null : item.originalAmount().stripTrailingZeros().toPlainString());
            append(canonical,
                    item.originalCurrencyCode() == null ? null
                                                        : item.originalCurrencyCode().trim().toUpperCase(Locale.ROOT));

            // 금융 입력 외에도 견적과 실제 확인 리비전, 원본 위치를 고정해 편집 후 새 요청을 구분한다.
            append(canonical, item.transactionDate());
            append(canonical, normalized(item.transactionTime()));
            append(canonical, normalized(item.memo()));
            append(canonical, normalized(item.conversionQuoteId()));
            append(canonical, normalized(item.sourceImageId()));
            append(canonical, item.analysisRevision());
            append(canonical, normalized(item.amountPolicyVersion()));
            append(canonical, normalized(item.amountReason()));
            append(canonical, normalized(item.reviewStatus()));
            append(canonical, normalized(item.reviewMode()));
            append(canonical, item.draftRevision());
            append(canonical, item.reviewedRevision());
            append(canonical, item.sourceRegion());
            append(canonical, item.branchOmittedByUser());
        });
        return digest(canonical.toString());
    }

    private static String normalized(String value) {
        return value == null ? null : value.trim();
    }

    // 필드 값 안에 구분 문자가 있더라도 항목의 경계를 유지하도록 길이를 앞에 쓴다.
    private static void append(StringBuilder value, Object field) {
        String text = field == null ? "-" : field.toString();
        value.append(text.length()).append(':').append(text).append('|');
    }

    // 표준 입력을 UTF-8로 인코딩해 SHA-256 지문으로 만들고 전체 본문을 다시 보관하지 않는다.
    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable.", impossible);
        }
    }
}
