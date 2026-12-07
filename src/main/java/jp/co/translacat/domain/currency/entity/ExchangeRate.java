package jp.co.translacat.domain.currency.entity;

import jakarta.persistence.*;

import jp.co.translacat.global.jpa.BaseAuditable;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

/**
 * A daily quote: target currency units per ONE source currency unit.
 */
@Getter
@Entity
@Table(name = "exchange_rate",
        uniqueConstraints = @UniqueConstraint(name = "uk_exchange_rate_daily",
                columnNames = {"source_currency_code", "target_currency_code", "requested_rate_date", "provider"}))
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ExchangeRate extends BaseAuditable {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;

    // ISO codes independent of the enabled account-book currency master.
    @Column(nullable = false, length = 3) private String sourceCurrencyCode;

    @Column(nullable = false, length = 3) private String targetCurrencyCode;

    @Column(nullable = false, precision = 38, scale = 18) private BigDecimal rate;

    @Column(nullable = false) private LocalDate requestedRateDate;

    @Column(nullable = false) private LocalDate rateDate;

    @Column(nullable = false, length = 50) private String provider;

    /**
     * UTC instant when this provider value was retrieved. Null only for legacy rows.
     */
    @Column(name = "rate_fetched_at") private Instant rateFetchedAt;

    /**
     * 通貨ペアを照会した日と、提供元で実際に適用された日を分けて保存するレートを組み立てる。
     * 取得時刻はデータベースのマイクロ秒精度へ切り捨てる。同一通貨と取得時刻のない値では null を保存できる。
     */
    public static ExchangeRate create(String source, String target, BigDecimal rate, LocalDate requested,
            LocalDate effective, String provider, Instant fetchedAt) {
        ExchangeRate value = new ExchangeRate();
        value.sourceCurrencyCode = source;
        value.targetCurrencyCode = target;
        value.rate = rate;
        value.requestedRateDate = requested;
        value.rateDate = effective;
        value.provider = provider;
        // 見積もりでハッシュを計算する前に TIMESTAMP(6) にそろえる。
        // 保存して読み直しただけで、確認済みの同じレートを変更扱いにしないため。
        value.rateFetchedAt = fetchedAt == null ? null : fetchedAt.truncatedTo(ChronoUnit.MICROS);
        return value;
    }

    /**
     * 現在の取得時刻を使ってレートを作成する。照会日と適用日は呼び出し元が渡す。
     */
    public static ExchangeRate create(
            String source, String target, BigDecimal rate, LocalDate requested, LocalDate effective, String provider) {
        return create(source, target, rate, requested, effective, provider, Instant.now());
    }

    public static ExchangeRate identity(String currency, LocalDate requested) {
        return create(currency, currency, BigDecimal.ONE, requested, requested, "IDENTITY", null);
    }

    /**
     * 既存の通貨ペア・照会日・提供元に、正のレートと新しい適用日・取得時刻を反映する。
     * 必須値が欠けるかレートが 0 以下なら、どのフィールドも更新する前に IllegalArgumentException を送出する。
     */
    public void refresh(BigDecimal newRate, LocalDate effective, Instant fetchedAt) {
        if (newRate == null
                || newRate.signum() <= 0
                || effective == null
                || fetchedAt == null) {
            throw new IllegalArgumentException("A refreshed exchange rate must be complete.");
        }

        // 一式そろった提供元の観測だけを採用し、取得時刻を保存時と同じ単位に正規化する。
        this.rate = newRate;
        this.rateDate = effective;
        this.rateFetchedAt = fetchedAt.truncatedTo(ChronoUnit.MICROS);
    }
}
