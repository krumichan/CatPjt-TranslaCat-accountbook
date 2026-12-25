package jp.co.translacat.domain.accountbook.analysis.service;

import jakarta.persistence.EntityManager;
import jp.co.translacat.domain.accountbook.accountbook.entity.AccountBook;
import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.analysis.dto.SpendingAnalysisDtos.PeriodType;
import jp.co.translacat.domain.accountbook.analysis.dto.SpendingAnalysisDtos.Request;
import jp.co.translacat.domain.accountbook.transaction.entity.AccountBookTransaction;
import jp.co.translacat.domain.accountbook.transaction.enums.AccountBookTransactionType;
import jp.co.translacat.domain.currency.entity.Currency;
import jp.co.translacat.global.config.QueryDslConfig;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@DataJpaTest(showSql = false, properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop", "spring.jpa.properties.hibernate.generate_statistics=true",
        "spring.sql.init.mode=never"
})
@Import({QueryDslConfig.class, SpendingAnalysisSnapshotService.class})
class SpendingAnalysisSnapshotCostTest {
    @Autowired EntityManager entities;
    @Autowired SpendingAnalysisSnapshotService snapshots;
    @MockitoBean AccountBookAccessService access;

    private AccountBook book;

    @BeforeEach
    void fixture() {
        var currency = Currency.create("USD", "US Dollar", "$", 2, false);
        entities.persist(currency);
        book = AccountBook.create(19L, currency, "Analysis", "Test");
        entities.persist(book);
        when(access.getAccessibleAccountBook(book.getId(), 19L)).thenReturn(book);
    }

    /** 월 비교는 두 원장 범위 조회만 수행하고, 이전 달 밖의 근거가 바뀌어도 결과를 무효화한다. */
    @Test
    void reusesHistoricalScanAndInvalidatesWhenOlderEvidenceChanges() {
        // 준비: 비교 월과 과거 문맥은 다른 기간이며, 두 종류의 거래를 지문에 넣는다.
        add("2024-02-08", "100.00000000", "Current");
        add("2024-01-31", "8.12000000", "Previous");
        var old = add("2023-07-01", "4.00000000", "History");
        entities.flush();
        var stats = entities.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        stats.clear();

        var request = new Request(PeriodType.MONTHLY, 2024, 2, "ko", null);
        var before = snapshots.current(book.getId(), 19L, request);

        // 검증: 현재·과거 12개월의 짧은 페이지 두 개만 읽고, 준비 경로와 같은 지문을 유지한다.
        assertThat(stats.getQueryExecutionCount()).isEqualTo(2);
        var prepared = snapshots.prepare(book.getId(), 19L, request);
        assertThat(prepared.fingerprint()).isEqualTo(before.snapshotFingerprint());
        assertThat(prepared.input().previousPeriod().totalExpense()).isEqualTo("8.12000000");
        assertThat(prepared.input().previousPeriod().transactionCount()).isEqualTo(1);

        old.update(AccountBookTransactionType.EXPENSE, new BigDecimal("4.00000000"), "Purchase", "Shop", "생활",
                old.getTransactionDate(), "Corrected historical note");
        entities.flush();
        var after = snapshots.current(book.getId(), 19L, request);
        assertThat(after.snapshotFingerprint()).isNotEqualTo(before.snapshotFingerprint());
        assertThat(after.totalExpense()).isEqualTo(before.totalExpense());
    }

    /** 12개월을 넘는 사용자 비교 기간은 과거 근거 범위를 넓히지 않고 실제 전체 기간을 합산한다. */
    @Test
    void preservesComparisonOutsideTwelveMonthHistory() {
        add("2022-08-01", "21.00000000", "Comparison beyond history");
        add("2023-08-01", "13.00000000", "Inside history");
        add("2024-08-01", "5.00000000", "Current");
        entities.flush();
        var request = new Request(PeriodType.CUSTOM, 2024, null, "en", null, null, null,
                LocalDate.parse("2024-01-01"), LocalDate.parse("2025-07-01"));

        var snapshot = snapshots.prepare(book.getId(), 19L, request);

        assertThat(snapshot.input().previousPeriod().transactionCount()).isEqualTo(2);
        assertThat(snapshot.input().previousPeriod().totalExpense()).isEqualTo("34.00000000");
        assertThat(snapshot.input().historicalTransactions()).hasSize(1);
        assertThat(snapshots.current(book.getId(), 19L, request).snapshotFingerprint())
                .isEqualTo(snapshot.fingerprint());
    }

    // 실제 영속성 계층에서 금액과 메모 열의 변경을 검증할 수 있게 지출 한 건을 등록한다.
    private AccountBookTransaction add(String date, String money, String note) {
        var transaction = AccountBookTransaction.create(book, AccountBookTransactionType.EXPENSE,
                new BigDecimal(money), "Purchase", "Shop", "생활", LocalDate.parse(date), note);
        entities.persist(transaction);
        return transaction;
    }
}
