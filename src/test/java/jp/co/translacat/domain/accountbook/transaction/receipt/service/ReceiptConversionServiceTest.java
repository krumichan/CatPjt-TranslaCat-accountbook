package jp.co.translacat.domain.accountbook.transaction.receipt.service;

import jp.co.translacat.domain.currency.entity.Currency;
import jp.co.translacat.domain.currency.entity.ExchangeRate;
import jp.co.translacat.domain.currency.service.ExchangeRateService;
import jp.co.translacat.domain.currency.service.RateUnavailableException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ReceiptConversionServiceTest {
    final ExchangeRateService rates = mock(ExchangeRateService.class);
    final ReceiptConversionService service = new ReceiptConversionService(rates);
    final LocalDate date = LocalDate.of(2026, 9, 12);

    Currency target(String code, int digits) {
        return Currency.create(code, code, code, digits, false);
    }

    // 桁数の異なる帳簿通貨に対し、中間計算を丸めず積を求め、最後に指定精度で丸めることを確認する。
    @ParameterizedTest
    @CsvSource({"JPY,0,1851", "USD,2,1851.39", "KWD,3,1851.391"})
    void roundsTargetPrecisionAfterExactMultiplication(String code, int decimals, String expected) {
        // 照会したときに固定されたレート観測が返るように準備する。
        when(rates.getRate("EUR", code, date))
                .thenReturn(
                        ExchangeRate.create("EUR", code, new BigDecimal("150.031666666666666666"), date, date, "FAKE"));

        // レート付きの応答で換算し、金額と一緒に公開される換算状態を確認する。
        var result = service.convert(new BigDecimal("12.34"), "EUR", date, target(code, decimals));
        assertThat(result.convertedAmount()).isEqualByComparingTo(expected);
        assertThat(result.convertedAmount().scale()).isEqualTo(decimals);
        assertThat(result.originalAmount()).isEqualByComparingTo("12.34");
        assertThat(result.roundingPrecision()).isEqualTo(decimals);
        assertThat(result.roundingMode()).isEqualTo("HALF_UP");
        assertThat(result.conversionPolicyVersion()).isEqualTo("receipt-fx-v1");
        assertThat(result.conversionQuoteId()).matches("[a-f0-9]{64}");
        assertThat(result.convertedAt()).isNotNull();
    }

    // 照会日に公表値がないとき、要求日と実際に使った前日に公表された値の適用日を区別する。
    @Test
    void recordsHistoricalFallbackSeparately() {
        // 照会したときに固定されたレート観測が返るように準備する。
        when(rates.getRate("USD", "JPY", date))
                .thenReturn(ExchangeRate.create("USD", "JPY", new BigDecimal("150"), date, date.minusDays(1), "FAKE"));

        // レート付きの応答で換算し、金額と一緒に公開される換算状態を確認する。
        var result = service.convert(new BigDecimal("10"), "USD", date, target("JPY", 0));
        assertThat(result.requestedRateDate()).isEqualTo(date);
        assertThat(result.effectiveRateDate()).isEqualTo(date.minusDays(1));
        assertThat(result.rateDateFallback()).isTrue();
        assertThat(result.warnings()).contains("PREVIOUS_PUBLISHED_RATE");
    }

    // 同一通貨は換算不要としつつ、帳簿通貨の最小単位を持つ 10 進値を返す。
    @Test
    void sameCurrencyStillRoundsToCurrencyMinorUnits() {
        // 照会したときに固定されたレート観測が返るように準備する。
        when(rates.getRate("KWD", "KWD", date))
                .thenReturn(ExchangeRate.create("KWD", "KWD", BigDecimal.ONE, date, date, "IDENTITY"));

        // レート付きの応答で換算し、金額と一緒に公開される換算状態を確認する。
        var result = service.convert(new BigDecimal("10.125"), "KWD", date, target("KWD", 3));
        assertThat(result.convertedAmount()).isEqualByComparingTo("10.125");
        assertThat(result.conversionStatus()).isEqualTo("NOT_REQUIRED");
    }

    // 為替レートを取得できないとき、換算額・レートを確定値として返さない。
    @Test
    void unavailableRateHasNoConvertedAmount() {
        // 照会したときに固定されたレート観測が返るように準備する。
        when(rates.getRate("USD", "JPY", date)).thenThrow(new RateUnavailableException());

        // レート付きの応答で換算し、金額と一緒に公開される換算状態を確認する。
        var result = service.convert(BigDecimal.TEN, "USD", date, target("JPY", 0));
        assertThat(result.conversionStatus()).isEqualTo("RATE_UNAVAILABLE");
        assertThat(result.convertedAmount()).isNull();
        assertThat(result.exchangeRate()).isNull();
    }

    // 元の日付がなければ補完してレートを照会せず、確認が必要と通知する。
    @Test
    void missingDateNeedsReviewWithoutInventedHistoricalDate() {
        var result = service.convert(BigDecimal.TEN, "USD", null, target("JPY", 0));
        assertThat(result.conversionStatus()).isEqualTo("NEEDS_REVIEW");
        assertThat(result.requestedRateDate()).isNull();
        verifyNoInteractions(rates);
    }

    // 通貨の欠落、負額または許容精度を超える金額は、レートを参照する前に確認対象へ送る。
    @Test
    void missingCurrencyAndInvalidAmountNeedReview() {
        assertThat(service.convert(BigDecimal.TEN, null, date, target("JPY", 0)).conversionStatus())
                .isEqualTo("NEEDS_REVIEW");
        assertThat(service.convert(new BigDecimal("-1"), "USD", date, target("JPY", 0)).conversionStatus())
                .isEqualTo("NEEDS_REVIEW");
        assertThat(service.convert(new BigDecimal("0.000000001"), "USD", date, target("JPY", 0)).conversionStatus())
                .isEqualTo("NEEDS_REVIEW");
        verifyNoInteractions(rates);
    }

    @Test
    void roundedZeroCannotBeRegistered() {
        when(rates.getRate("USD", "JPY", date))
                .thenReturn(ExchangeRate.create("USD", "JPY", BigDecimal.ONE, date, date, "FAKE"));
        assertThat(service.convert(new BigDecimal("0.1"), "USD", date, target("JPY", 0)).registrable()).isFalse();
    }

    // 同じ入力・レートでも、別帳簿で同じ見積もりを再利用できないことを確認する。
    @Test
    void quoteCannotBeReusedForAnotherAccountBook() {
        // 照会したときに固定されたレート観測が返るように準備する。
        when(rates.getRate("USD", "JPY", date))
                .thenReturn(ExchangeRate.create("USD", "JPY", new BigDecimal("150"), date, date, "FAKE",
                        Instant.parse("2026-09-12T01:02:03Z")));

        // 準備した二つの呼び出しの条件を比較し、見積もりの識別子だけが意図した理由で変わるかを確認する。
        var first = service.convert(BigDecimal.TEN, "USD", date, target("JPY", 0), 10L);
        var second = service.convert(BigDecimal.TEN, "USD", date, target("JPY", 0), 11L);
        assertThat(first.conversionQuoteId()).isNotEqualTo(second.conversionQuoteId());
    }

    // 換算レートが同じでも取得時刻が更新されたときは古い見積もりを無効にする。
    @Test
    void refreshedProviderObservationInvalidatesEarlierQuote() {
        // 照会したときに固定されたレート観測が返るように準備する。
        when(rates.getRate("USD", "JPY", date))
                .thenReturn(ExchangeRate.create("USD", "JPY", new BigDecimal("150"), date, date, "FAKE",
                                    Instant.parse("2026-09-12T01:02:03Z")),
                        ExchangeRate.create("USD", "JPY", new BigDecimal("150"), date, date, "FAKE",
                                Instant.parse("2026-09-12T01:03:03Z")));

        // 準備した二つの呼び出しの条件を比較し、見積もりの識別子だけが意図した理由で変わるかを確認する。
        var first = service.convert(BigDecimal.TEN, "USD", date, target("JPY", 0), 10L);
        var refreshed = service.convert(BigDecimal.TEN, "USD", date, target("JPY", 0), 10L);
        assertThat(first.conversionQuoteId()).isNotEqualTo(refreshed.conversionQuoteId());
    }
}
