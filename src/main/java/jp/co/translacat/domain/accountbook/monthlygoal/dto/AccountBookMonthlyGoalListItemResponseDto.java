package jp.co.translacat.domain.accountbook.monthlygoal.dto;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;

import jp.co.translacat.domain.accountbook.common.serialization.DecimalStringSerializer;

import java.math.BigDecimal;
import java.math.RoundingMode;

public record AccountBookMonthlyGoalListItemResponseDto(Long id, Long accountBookId, Integer year, Integer month,
        @JsonSerialize(using = DecimalStringSerializer.class) BigDecimal goalAmount,
        @JsonSerialize(using = DecimalStringSerializer.class) BigDecimal expenseAmount,
        @JsonSerialize(using = DecimalStringSerializer.class) BigDecimal remainingAmount, Integer usageRate,
        Boolean exceeded) {
    public AccountBookMonthlyGoalListItemResponseDto(
            Long id, Long accountBookId, Integer year, Integer month, BigDecimal goalAmount, BigDecimal expenseAmount) {
        this(id, accountBookId, year, month, goalAmount, normalizeExpenseAmount(expenseAmount),
                calculateRemainingAmount(goalAmount, expenseAmount), calculateUsageRate(goalAmount, expenseAmount),
                isExceeded(goalAmount, expenseAmount));
    }

    private static BigDecimal normalizeExpenseAmount(BigDecimal expenseAmount) {
        return expenseAmount == null ? BigDecimal.ZERO : expenseAmount;
    }

    // 未集計の支出を 0 として、目標までの残額を計算する。超過分は負の残額にせず 0 を返す。
    private static BigDecimal calculateRemainingAmount(BigDecimal goalAmount, BigDecimal expenseAmount) {
        BigDecimal normalizedExpenseAmount = normalizeExpenseAmount(expenseAmount);

        BigDecimal remainingAmount = goalAmount.subtract(normalizedExpenseAmount);

        return remainingAmount.max(BigDecimal.ZERO);
    }

    // 正の目標額に対する使用率を整数パーセントに四捨五入する。目標が未設定か 0 以下なら 0。
    private static Integer calculateUsageRate(BigDecimal goalAmount, BigDecimal expenseAmount) {
        BigDecimal normalizedExpenseAmount = normalizeExpenseAmount(expenseAmount);

        // 分母に使える目標が確定してから比率を算出する。
        if (goalAmount == null || goalAmount.compareTo(BigDecimal.ZERO) <= 0) {
            return 0;
        }

        return normalizedExpenseAmount.multiply(BigDecimal.valueOf(100))
                .divide(goalAmount, 0, RoundingMode.HALF_UP)
                .intValue();
    }

    private static Boolean isExceeded(BigDecimal goalAmount, BigDecimal expenseAmount) {
        BigDecimal normalizedExpenseAmount = normalizeExpenseAmount(expenseAmount);

        return goalAmount != null && normalizedExpenseAmount.compareTo(goalAmount) > 0;
    }
}
