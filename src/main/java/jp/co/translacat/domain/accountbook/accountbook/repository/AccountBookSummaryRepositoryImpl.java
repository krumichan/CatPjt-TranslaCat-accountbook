package jp.co.translacat.domain.accountbook.accountbook.repository;

import com.querydsl.core.types.Expression;
import com.querydsl.core.types.dsl.CaseBuilder;
import com.querydsl.core.types.dsl.Expressions;
import com.querydsl.core.types.dsl.NumberExpression;
import com.querydsl.jpa.impl.JPAQueryFactory;
import jp.co.translacat.domain.accountbook.accountbook.dto.AccountBookSummaryResponseDto;
import jp.co.translacat.domain.accountbook.transaction.enums.AccountBookTransactionType;
import jp.co.translacat.global.utils.QueryDslUtil;
import jp.co.translacat.global.utils.ValueUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;

import static jp.co.translacat.domain.accountbook.accountbook.entity.QAccountBook.accountBook;
import static jp.co.translacat.domain.accountbook.transaction.entity.QAccountBookTransaction.accountBookTransaction;

@Repository
@RequiredArgsConstructor
public class AccountBookSummaryRepositoryImpl implements AccountBookSummaryRepositoryCustom {
    private final JPAQueryFactory queryFactory;

    /**
     * 指定帳簿の収入・支出・残高と取引件数を取得する。年・月が null の次元には絞り込みを加えない。
     * 取引のない場合は金額と件数を 0 にそろえる。呼び出し元は必要なアクセス条件を別途確認する。
     */
    @Override
    public AccountBookSummaryResponseDto getSummary(Long accountBookId, Integer year, Integer month) {
        // 同じ年月式を収入・支出・件数で共有して集計範囲のずれを防ぐ。
        NumberExpression<Integer> transactionYear = QueryDslUtil.yearOf(accountBookTransaction.transactionDate);
        NumberExpression<Integer> transactionMonth = QueryDslUtil.monthOf(accountBookTransaction.transactionDate);

        BigDecimal incomeAmount = sumAmountByType(
                accountBookId, year, month, AccountBookTransactionType.INCOME, transactionYear, transactionMonth);

        BigDecimal expenseAmount = sumAmountByType(
                accountBookId, year, month, AccountBookTransactionType.EXPENSE, transactionYear, transactionMonth);

        Long transactionCount = queryFactory.select(accountBookTransaction.id.count())
                                        .from(accountBookTransaction)
                                        .where(accountBookTransaction.accountBook.id.eq(accountBookId),
                                                year != null ? transactionYear.eq(year) : null,
                                                month != null ? transactionMonth.eq(month) : null)
                                        .fetchOne();

        var currency = queryFactory.select(accountBook.currency.code, accountBook.currency.decimalPlaces)
                               .from(accountBook)
                               .where(accountBook.id.eq(accountBookId))
                               .fetchOne();

        // 集約値が未記録でも、残高計算と応答で金額・件数を一定の型にそろえる。
        BigDecimal normalizedIncomeAmount = ValueUtil.defaultIfNull(incomeAmount, BigDecimal.ZERO);
        BigDecimal normalizedExpenseAmount = ValueUtil.defaultIfNull(expenseAmount, BigDecimal.ZERO);
        Long normalizedTransactionCount = ValueUtil.defaultIfNull(transactionCount, 0L);

        return new AccountBookSummaryResponseDto(accountBookId,
                currency == null ? null : currency.get(accountBook.currency.code),
                currency == null ? null : currency.get(accountBook.currency.decimalPlaces), normalizedIncomeAmount,
                normalizedExpenseAmount, normalizedIncomeAmount.subtract(normalizedExpenseAmount),
                normalizedTransactionCount);
    }

    private Expression<BigDecimal> amountIfType(AccountBookTransactionType type) {
        return new CaseBuilder()
                .when(accountBookTransaction.type.eq(type))
                .then(accountBookTransaction.amount)
                .otherwise(BigDecimal.ZERO);
    }

    private BigDecimal sumAmountByType(Long accountBookId, Integer year, Integer month, AccountBookTransactionType type,
            NumberExpression<Integer> transactionYear, NumberExpression<Integer> transactionMonth) {
        return queryFactory
                .select(Expressions.numberTemplate(BigDecimal.class, "coalesce(sum({0}), 0)", amountIfType(type)))
                .from(accountBookTransaction)
                .where(accountBookTransaction.accountBook.id.eq(accountBookId),
                        year != null ? transactionYear.eq(year) : null,
                        month != null ? transactionMonth.eq(month) : null)
                .fetchOne();
    }
}
