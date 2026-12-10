package jp.co.translacat.domain.accountbook.transaction.receipt.service;

import jp.co.translacat.domain.accountbook.transaction.receipt.dto.ReceiptConversionResponseDto;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Deterministic proof of the exact source facts and server-side monetary decision reviewed by a user.
 */
final class ReceiptConversionQuote {
    static final String POLICY_VERSION = "receipt-fx-v1";
    static final String ROUNDING_MODE = "HALF_UP";

    private ReceiptConversionQuote() {
    }

    static String id(ReceiptConversionResponseDto value, Long accountBookId) {
        return id(value, accountBookId, null);
    }

    /**
     * 장부와 환산 결정, 현재 결제 근거를 묶어 확인한 견적의 식별자를 만든다.
     * 등록할 수 없는 상태면 null을 반환한다. 환율·거래일·반올림 정책 또는 결제 근거가 바뀌면 견적을 다시 비교할 수 있다.
     */
    static String id(ReceiptConversionResponseDto value, Long accountBookId, String amountFingerprint) {
        if (!value.registrable())
            return null;

        // 장부와 금액, 적용 환율의 기준을 고정 순서로 포함해 다른 장부 또는 다른 금액에 재사용되지 않게 한다.
        String canonical = String.join("|", text(accountBookId), text(value.originalCurrencyCode()),
                decimal(value.originalAmount()), text(value.accountBookCurrencyCode()),
                decimal(value.convertedAmount()), decimal(value.exchangeRate()), text(value.requestedRateDate()),
                text(value.effectiveRateDate()), text(value.exchangeRateProvider()), text(value.rateFetchedAt()),
                Integer.toString(value.roundingPrecision()), text(value.roundingMode()),
                text(value.conversionPolicyVersion()), text(amountFingerprint));

        // 표준화한 전체 필드를 해시해 등록 시 확인할 짧은 식별자로 반환한다.
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable.", impossible);
        }
    }

    private static String decimal(BigDecimal value) {
        return value == null ? "-" : value.stripTrailingZeros().toPlainString();
    }

    private static String text(Object value) {
        String text = value == null ? "-" : value.toString();
        return text.length() + ":" + text;
    }
}
