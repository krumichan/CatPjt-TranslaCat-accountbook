package jp.co.translacat.domain.accountbook.transaction.receipt.service;

import jp.co.translacat.domain.accountbook.transaction.receipt.dto.ReceiptConversionResponseDto;
import jp.co.translacat.domain.currency.entity.Currency;
import jp.co.translacat.domain.currency.service.ExchangeRateService;
import jp.co.translacat.domain.currency.service.MoneyAmount;
import jp.co.translacat.domain.currency.service.RateUnavailableException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

@Service
@Slf4j
public class ReceiptConversionService {
    private final ExchangeRateService rates;
    private final Clock clock;

    @Autowired
    public ReceiptConversionService(ExchangeRateService rates) {
        this(rates, Clock.systemUTC());
    }

    ReceiptConversionService(ExchangeRateService rates, Clock clock) {
        this.rates = rates;
        this.clock = clock;
    }

    /** 帳簿に関連付けない換算結果を返す。換算できない入力は確認用の状態と警告で返す。 */
    public ReceiptConversionResponseDto convert(BigDecimal amount, String source, LocalDate date, Currency target) {
        return convert(amount, source, date, target, null);
    }

    public ReceiptConversionResponseDto convert(
            BigDecimal amount, String source, LocalDate date, Currency target, Long accountBookId) {
        return convert(amount, source, date, target, accountBookId, null);
    }

    /** 支払内訳の指紋を見積 ID に結び付け、後続の一括登録で再検証できる換算結果を返す。 */
    public ReceiptConversionResponseDto convert(BigDecimal amount, String source, LocalDate date, Currency target,
            Long accountBookId, String amountFingerprint) {
        // 正規の通貨と精度に合う正の金額、未来でない日付の順に検査する。要確認の入力ではレートを取得しない。
        String normalized;
        try {
            normalized = ExchangeRateService.normalizeCode(source);
        } catch (IllegalArgumentException e) {
            return review(amount, source, date, target, "CURRENCY_REQUIRES_REVIEW");
        }
        if (amount == null || amount.signum() <= 0 || amount.stripTrailingZeros().scale() > 8
                || (long) amount.precision() - amount.scale() > 20)
            return review(amount, normalized, date, target, "AMOUNT_REQUIRES_REVIEW");
        if (date == null || date.isAfter(LocalDate.now(clock)))
            return review(amount, normalized, date, target, "DATE_REQUIRES_REVIEW");

        try {
            var rate = rates.getRate(normalized, target.getCode(), date);
            // 38,18 で保存した公表レートを先に掛け、帳簿通貨の桁数で最後に一度だけ丸める。
            BigDecimal converted = MoneyAmount.positive(amount.multiply(rate.getRate()), target);
            boolean fallback = !date.equals(rate.getRateDate());
            Instant convertedAt = clock.instant();
            var result = new ReceiptConversionResponseDto(amount, normalized, target.getCode(), converted,
                    rate.getRate(), date, rate.getRateDate(), rate.getProvider(), rate.getRateFetchedAt(), convertedAt,
                    target.getDecimalPlaces(), ReceiptConversionQuote.ROUNDING_MODE,
                    ReceiptConversionQuote.POLICY_VERSION, null,
                    normalized.equals(target.getCode()) ? "NOT_REQUIRED" : "CONVERTED", fallback,
                    fallback ? List.of("PREVIOUS_PUBLISHED_RATE") : List.of());
            // 計算結果、実際に適用した日付と丸め方を確定してから見積 ID を作り、後続の登録で同じ条件を照合する。
            return withQuote(result, accountBookId, amountFingerprint);
        } catch (RateUnavailableException e) {
            log.warn("receipt_conversion source={} target={} requested={} status=RATE_UNAVAILABLE", normalized,
                    target.getCode(), date);
            return new ReceiptConversionResponseDto(amount, normalized, target.getCode(), null, null, date, null, null,
                    null, null, target.getDecimalPlaces(), ReceiptConversionQuote.ROUNDING_MODE,
                    ReceiptConversionQuote.POLICY_VERSION, null, "RATE_UNAVAILABLE", false,
                    List.of("RATE_UNAVAILABLE"));
        } catch (IllegalArgumentException e) {
            return review(amount, normalized, date, target, "AMOUNT_REQUIRES_REVIEW");
        }
    }

    // 修正に必要な入力と警告だけを残す。換算値や見積 ID が確定したように見せない。
    private ReceiptConversionResponseDto review(
            BigDecimal amount, String source, LocalDate date, Currency target, String warning) {
        return new ReceiptConversionResponseDto(amount, source, target.getCode(), null, null, date, null, null, null,
                null, target.getDecimalPlaces(), ReceiptConversionQuote.ROUNDING_MODE,
                ReceiptConversionQuote.POLICY_VERSION, null, "NEEDS_REVIEW", false, List.of(warning));
    }

    // 換算済み DTO の既存項目を保ち、後続の照合に使う帳簿と支払内訳に結び付けた見積 ID を付ける。
    private ReceiptConversionResponseDto withQuote(
            ReceiptConversionResponseDto value, Long accountBookId, String amountFingerprint) {
        return new ReceiptConversionResponseDto(value.originalAmount(), value.originalCurrencyCode(),
                value.accountBookCurrencyCode(), value.convertedAmount(), value.exchangeRate(),
                value.requestedRateDate(), value.effectiveRateDate(), value.exchangeRateProvider(),
                value.rateFetchedAt(), value.convertedAt(), value.roundingPrecision(), value.roundingMode(),
                value.conversionPolicyVersion(), ReceiptConversionQuote.id(value, accountBookId, amountFingerprint),
                value.conversionStatus(), value.rateDateFallback(), value.warnings());
    }
}
