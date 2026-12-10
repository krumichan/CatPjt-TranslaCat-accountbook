package jp.co.translacat.domain.accountbook.monthlygoal.facade;

import jp.co.translacat.domain.accountbook.monthlygoal.dto.AccountBookMonthlyGoalListItemResponseDto;
import jp.co.translacat.domain.accountbook.monthlygoal.dto.AccountBookMonthlyGoalRequestDto;
import jp.co.translacat.domain.accountbook.monthlygoal.dto.AccountBookMonthlyGoalResponseDto;
import jp.co.translacat.domain.accountbook.monthlygoal.entity.AccountBookMonthlyGoal;
import jp.co.translacat.domain.accountbook.monthlygoal.service.AccountBookMonthlyGoalService;
import jp.co.translacat.domain.accountbook.transaction.query.AccountBookTransactionQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

@Component
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AccountBookMonthlyGoalFacade {
    private final AccountBookMonthlyGoalService accountBookMonthlyGoalService;
    private final AccountBookTransactionQueryService accountBookTransactionQueryService;

    /**
     * アクセス可能な帳簿の指定月の目標と実際の支出を返す。目標が未登録でも支出は返す。
     */
    public AccountBookMonthlyGoalResponseDto getMonthlyGoal(
            Long accountBookId, Integer year, Integer month, Long userId) {
        // 目標の照会ではじめに会員としてのアクセスを確認し、権限が確定してから帳簿の支出を集計する。
        AccountBookMonthlyGoal monthlyGoal =
                accountBookMonthlyGoalService.getMonthlyGoalOrNull(accountBookId, year, month, userId);

        BigDecimal expenseAmount =
                accountBookTransactionQueryService.getMonthlyExpenseAmount(accountBookId, year, month);

        return AccountBookMonthlyGoalResponseDto.of(accountBookId, year, month, monthlyGoal, expenseAmount);
    }

    public List<AccountBookMonthlyGoalListItemResponseDto> getMonthlyGoalList(Long accountBookId, Long userId) {
        return accountBookMonthlyGoalService.getMonthlyGoalList(accountBookId, userId);
    }

    /**
     * アクセス可能な帳簿の指定月に目標額を保存し、同じ月の支出を含めた応答を返す。
     * 目標の保存が失敗したときは、その値を使った利用率を応答しない。
     */
    @Transactional
    public AccountBookMonthlyGoalResponseDto saveMonthlyGoal(
            Long accountBookId, AccountBookMonthlyGoalRequestDto request, Long userId) {
        AccountBookMonthlyGoal savedGoal =
                accountBookMonthlyGoalService.saveMonthlyGoal(accountBookId, request, userId);

        // 保存した目標に対して正しい月の使用率を返すため、要求が示す同じ月の支出を取得する。
        BigDecimal expenseAmount = accountBookTransactionQueryService.getMonthlyExpenseAmount(
                accountBookId, request.year(), request.month());

        return AccountBookMonthlyGoalResponseDto.of(
                accountBookId, request.year(), request.month(), savedGoal, expenseAmount);
    }

    @Transactional
    public Boolean deleteMonthlyGoal(Long accountBookId, Integer year, Integer month, Long userId) {
        accountBookMonthlyGoalService.deleteMonthlyGoal(accountBookId, year, month, userId);

        return true;
    }
}