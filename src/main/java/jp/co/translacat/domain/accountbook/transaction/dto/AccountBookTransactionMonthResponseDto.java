package jp.co.translacat.domain.accountbook.transaction.dto;

public record AccountBookTransactionMonthResponseDto(
        String value, String label, Integer year, Integer month, Boolean currentMonth) {
    /**
     * 年と月から検索用の YYYY-MM と表示用の YYYY.MM を作成する。今月かどうかは呼び出し元が渡す。
     */
    public static AccountBookTransactionMonthResponseDto of(Integer year, Integer month, Boolean currentMonth) {
        String value = "%04d-%02d".formatted(year, month);
        String label = "%04d.%02d".formatted(year, month);

        return new AccountBookTransactionMonthResponseDto(value, label, year, month, currentMonth);
    }
}