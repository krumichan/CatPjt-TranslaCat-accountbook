package jp.co.translacat.domain.currency.service;

import jp.co.translacat.domain.currency.entity.Currency;

import java.math.BigDecimal;
import java.math.RoundingMode;

public final class MoneyAmount {
    private MoneyAmount() {
    }

    /** 帳簿通貨の精度に HALF_UP で丸め、繰り上がりも含めて DECIMAL(28,8) の範囲を確認する。 */
    public static BigDecimal normalize(BigDecimal amount, Currency currency) {
        if (amount == null || amount.signum() < 0)
            throw new IllegalArgumentException("Amount must not be negative.");
        if ((long) amount.precision() - amount.scale() > 20)
            throw new IllegalArgumentException("Amount is too large.");

        // 保存前に元の整数桁を確認してから通貨精度で丸める。過大な入力を丸めの処理へ渡さない。
        int decimals = currency.getDecimalPlaces();
        if (decimals < 0 || decimals > 8)
            throw new IllegalArgumentException("Currency decimal places must be between 0 and 8.");
        BigDecimal value = amount.setScale(decimals, RoundingMode.HALF_UP);

        // 丸めによる繰り上がりで整数桁が増えた場合も、保存可能な範囲を超えれば拒否する。
        if (value.precision() - value.scale() > 20)
            throw new IllegalArgumentException("Amount is too large.");
        return value;
    }

    /** 帳簿通貨で丸めた後も正の金額であることを保証する。 */
    public static BigDecimal positive(BigDecimal amount, Currency currency) {
        BigDecimal value = normalize(amount, currency);

        // 丸め前の正値でも通貨精度でゼロになる場合があるため、保存値に対して確認する。
        if (value.signum() <= 0)
            throw new IllegalArgumentException("Amount rounds to zero in the account-book currency.");
        return value;
    }
}
