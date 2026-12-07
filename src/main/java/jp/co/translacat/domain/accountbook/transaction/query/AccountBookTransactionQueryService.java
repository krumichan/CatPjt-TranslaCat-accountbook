package jp.co.translacat.domain.accountbook.transaction.query;

import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.transaction.dto.AccountBookStoreSuggestionResponseDto;
import jp.co.translacat.domain.accountbook.transaction.dto.AccountBookTransactionMonthResponseDto;
import jp.co.translacat.domain.accountbook.transaction.enums.AccountBookTransactionType;
import jp.co.translacat.domain.accountbook.transaction.repository.AccountBookTransactionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AccountBookTransactionQueryService {
    private final AccountBookAccessService accountBookAccessService;
    private final AccountBookTransactionRepository accountBookTransactionRepository;

    public BigDecimal getMonthlyExpenseAmount(Long accountBookId, Integer year, Integer month) {
        return accountBookTransactionRepository.sumExpenseAmountByMonth(accountBookId, year, month);
    }

    public BigDecimal getMonthlyExpenseAmount(Long accountBookId, Integer year, Integer month, Long userId) {
        accountBookAccessService.validateAccessible(accountBookId, userId);

        return getMonthlyExpenseAmount(accountBookId, year, month);
    }

    /**
     * 帳簿へアクセスできる利用者に検索可能な取引月を返す。
     * 今月に取引がなくても選択できるよう、今月が結果にないときだけ先頭に追加する。
     */
    public List<AccountBookTransactionMonthResponseDto> getTransactionMonths(Long accountBookId, Long userId) {
        accountBookAccessService.validateAccessible(accountBookId, userId);

        List<AccountBookTransactionMonthResponseDto> months =
                new ArrayList<>(accountBookTransactionRepository.findTransactionMonths(accountBookId));

        // 既存の取引月を読み終えた後、今月を補う必要があるかを判定して二重に表示しない。
        YearMonth currentYearMonth = YearMonth.now();
        String currentMonthValue = "%04d-%02d".formatted(currentYearMonth.getYear(), currentYearMonth.getMonthValue());
        boolean hasCurrentMonth = months.stream().anyMatch(month -> month.value().equals(currentMonthValue));

        if (!hasCurrentMonth) {
            months.addFirst(AccountBookTransactionMonthResponseDto.of(
                    currentYearMonth.getYear(), currentYearMonth.getMonthValue(), true));
        }

        return months;
    }

    public List<AccountBookStoreSuggestionResponseDto> getStoreSuggestions(
            Long accountBookId, AccountBookTransactionType type, String keyword, Long userId) {
        accountBookAccessService.validateAccessible(accountBookId, userId);

        return accountBookTransactionRepository.findStoreSuggestions(accountBookId, type, keyword);
    }
}
