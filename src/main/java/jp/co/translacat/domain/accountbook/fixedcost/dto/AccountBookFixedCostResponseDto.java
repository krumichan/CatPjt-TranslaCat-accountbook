package jp.co.translacat.domain.accountbook.fixedcost.dto;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;

import jp.co.translacat.domain.accountbook.common.serialization.DecimalStringSerializer;
import jp.co.translacat.domain.accountbook.fixedcost.entity.AccountBookFixedCost;

import java.math.BigDecimal;

public record AccountBookFixedCostResponseDto(Long id, Long accountBookId, String title, String storeName,
        String category, @JsonSerialize(using = DecimalStringSerializer.class) BigDecimal amount, Integer paymentDay,
        Integer startYear, Integer startMonth, Integer endYear, Integer endMonth, Integer lastGeneratedYear,
        Integer lastGeneratedMonth, String memo, Boolean active) {
    /**
     * 保存済み固定費を API の応答に変換する。金額は通貨精度を保った 10 進文字列として公開する。
     * 終了月と最終生成月が未設定の場合は、対応する年・月の両方に null を設定する。
     */
    public static AccountBookFixedCostResponseDto from(AccountBookFixedCost fixedCost) {
        // 開始月は必須。任意の月も年と月を同時に展開し、どちらか一方だけの値を返さない。
        return new AccountBookFixedCostResponseDto(fixedCost.getId(), fixedCost.getAccountBook().getId(),
                fixedCost.getTitle(), fixedCost.getStoreName(), fixedCost.getCategory(), fixedCost.getAmount(),
                fixedCost.getPaymentDay(), fixedCost.getStartMonth().getYear(),
                fixedCost.getStartMonth().getMonthValue(),
                fixedCost.getEndMonth() == null ? null : fixedCost.getEndMonth().getYear(),
                fixedCost.getEndMonth() == null ? null : fixedCost.getEndMonth().getMonthValue(),
                fixedCost.getLastGeneratedMonth() == null ? null : fixedCost.getLastGeneratedMonth().getYear(),
                fixedCost.getLastGeneratedMonth() == null ? null : fixedCost.getLastGeneratedMonth().getMonthValue(),
                fixedCost.getMemo(), fixedCost.getActive());
    }
}
