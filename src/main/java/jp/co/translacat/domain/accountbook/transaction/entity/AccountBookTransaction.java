package jp.co.translacat.domain.accountbook.transaction.entity;

import jakarta.persistence.*;
import jp.co.translacat.domain.accountbook.accountbook.entity.AccountBook;
import jp.co.translacat.domain.accountbook.transaction.enums.AccountBookTransactionSourceType;
import jp.co.translacat.domain.accountbook.transaction.enums.AccountBookTransactionType;
import jp.co.translacat.domain.currency.service.MoneyAmount;
import jp.co.translacat.global.jpa.BaseAuditable;
import jp.co.translacat.global.utils.DomainStringUtil;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Locale;

@Getter
@Entity
@Table(name = "account_book_transactions",
        uniqueConstraints =
        {
            @UniqueConstraint(name = "uk_account_book_transaction_source",
                    columnNames = {"account_book_id", "source_type", "source_id", "source_year", "source_month"})
        },
        indexes =
        { @Index(name = "ix_account_book_transactions_merchant_key", columnList = "account_book_id,merchant_key") })
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class AccountBookTransaction extends BaseAuditable {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;

    /**
     * 어느 가계부의 거래인지
     */
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "account_book_id", nullable = false)
    private AccountBook accountBook;

    /**
     * INCOME / EXPENSE
     */
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private AccountBookTransactionType type;

    /**
     * 금액
     */
    @Column(nullable = false, precision = 28, scale = 8) private BigDecimal amount;

    @Column(precision = 28, scale = 8) private BigDecimal originalAmount;
    @Column(length = 3) private String originalCurrencyCode;
    @Column(precision = 38, scale = 18) private BigDecimal exchangeRate;
    private LocalDate requestedRateDate;
    private LocalDate effectiveRateDate;
    @Column(length = 50) private String exchangeRateProvider;
    @Column(length = 3) private String targetCurrencyCode;
    private Instant rateFetchedAt;
    @Column(nullable = true) private Instant convertedAt;
    private Integer roundingPrecision;
    @Column(length = 20) private String roundingMode;
    @Column(length = 40) private String conversionPolicyVersion;
    @Column(length = 64) private String conversionQuoteId;

    @Column(precision = 28, scale = 8) private BigDecimal purchaseTotal;
    @Column(precision = 28, scale = 8) private BigDecimal bookAmount;
    @Column(columnDefinition = "TEXT") private String receiptPaymentBreakdownJson;
    @Column(precision = 28, scale = 8) private BigDecimal cashTendered;
    @Column(precision = 28, scale = 8) private BigDecimal changeAmount;
    @Column(length = 40) private String amountPolicyVersion;
    @Column(length = 100) private String amountReason;
    @Column(length = 20) private String amountReviewStatus;
    @Column(length = 100) private String receiptBranchName;
    @Column(length = 120) private String merchantKey;
    @Column(length = 100) private String receiptSourceImageId;
    private Integer receiptAnalysisRevision;
    @Column(length = 8) private String receiptTransactionTime;

    /**
     * 등록 가능한 영수증 환산 결과와 현재 거래 금액이 일치할 때만 환율·일자·정책 증빙을 기록한다.
     * @param conversion 확정 등록에 사용한 환산 결과.
     * @throws IllegalArgumentException 등록할 수 없는 결과이거나 환산 금액이 거래 금액과 다른 경우.
     */
    public void recordReceiptConversion(
            jp.co.translacat.domain.accountbook.transaction.receipt.dto.ReceiptConversionResponseDto conversion) {
        if (!conversion.registrable() || amount.compareTo(conversion.convertedAmount()) != 0) {
            throw new IllegalArgumentException("Receipt conversion does not match transaction amount.");
        }

        // 금액 일치를 확인한 뒤 거래 통화와 환율 조회 근거를 함께 보관한다.
        this.originalAmount = conversion.originalAmount();
        this.originalCurrencyCode = conversion.originalCurrencyCode();
        this.exchangeRate = conversion.exchangeRate();
        this.requestedRateDate = conversion.requestedRateDate();
        this.effectiveRateDate = conversion.effectiveRateDate();
        this.exchangeRateProvider = conversion.exchangeRateProvider();
        this.targetCurrencyCode = conversion.accountBookCurrencyCode();
        this.rateFetchedAt = conversion.rateFetchedAt();
        this.convertedAt = conversion.convertedAt();

        // 같은 금액을 재현할 수 있도록 반올림 설정과 견적 정책을 마지막에 남긴다.
        this.roundingPrecision = conversion.roundingPrecision();
        this.roundingMode = conversion.roundingMode();
        this.conversionPolicyVersion = conversion.conversionPolicyVersion();
        this.conversionQuoteId = conversion.conversionQuoteId();
    }

    /**
     * 환산을 기록한 거래에 영수증에서 확인한 금액과 분석 출처를 기록한다.
     * @throws IllegalArgumentException 기록할 장부 금액이 환산 원금과 다르거나 필수 출처 이미지 ID가 없는 경우.
     */
    public void recordReceiptFacts(BigDecimal purchaseTotal, BigDecimal bookAmount, String paymentBreakdownJson,
            BigDecimal cashTendered, BigDecimal changeAmount, String amountPolicyVersion, String amountReason,
            String amountReviewStatus, String branchName, String sourceImageId, Integer analysisRevision,
            String transactionTime) {
        // 앞서 기록한 환산 원금과 영수증의 장부 반영 금액을 대조한 뒤 금액과 결제 내역을 적는다.
        if (bookAmount == null || originalAmount == null || bookAmount.compareTo(originalAmount) != 0) {
            throw new IllegalArgumentException("Receipt amount facts do not match conversion.");
        }

        this.purchaseTotal = purchaseTotal;
        this.bookAmount = bookAmount;
        this.receiptPaymentBreakdownJson = paymentBreakdownJson;
        this.cashTendered = cashTendered;
        this.changeAmount = changeAmount;
        this.amountPolicyVersion = amountPolicyVersion;
        this.amountReason = amountReason;
        this.amountReviewStatus = amountReviewStatus;

        // 거래와 분석을 연결하는 이미지 ID는 필수로 저장하고, 지점·시각은 비어 있으면 null로 보관한다.
        this.receiptBranchName = DomainStringUtil.normalizeNullable(branchName);
        this.receiptSourceImageId =
                DomainStringUtil.normalizeRequired(sourceImageId, "Receipt source image id is required.");
        this.receiptAnalysisRevision = analysisRevision;
        this.receiptTransactionTime = DomainStringUtil.normalizeNullable(transactionTime);
    }

    /**
     * 거래명
     * 예: 점심, 월급, 전기세
     */
    @Column(nullable = false, length = 100) private String title;

    /**
     * 점포명
     * 예: 松屋, Amazon, 세븐일레븐
     */
    @Column(length = 100) private String storeName;

    /**
     * 카테고리
     * 예: 식비, 교통비, 월급
     */
    @Column(nullable = false, length = 50) private String category;

    /**
     * 거래일
     */
    @Column(nullable = false) private LocalDate transactionDate;

    @Enumerated(EnumType.STRING) @Column(length = 30) private AccountBookTransactionSourceType sourceType;

    private Long sourceId;

    private Integer sourceYear;

    private Integer sourceMonth;

    /**
     * 메모
     */
    @Column(length = 500) private String memo;

    /** 가계부 통화에 맞는 양수 금액과 필수 표시값을 갖는 수동 거래를 초기화한다. */
    private AccountBookTransaction(AccountBook accountBook, AccountBookTransactionType type, BigDecimal amount,
            String title, String storeName, String category, LocalDate transactionDate, String memo) {
        this.accountBook = accountBook;
        this.type = type;
        this.amount = MoneyAmount.positive(amount, accountBook.getCurrency());

        // 표시용 점포명을 먼저 정규화하고 같은 값에서 검색용 키를 파생한다.
        this.title = DomainStringUtil.normalizeRequired(title, "Title is required.");
        this.storeName = DomainStringUtil.normalizeNullable(storeName);
        this.merchantKey = merchantKey(this.storeName);
        this.category = DomainStringUtil.normalizeRequired(category, "Category is required.");
        this.transactionDate = transactionDate;
        this.memo = DomainStringUtil.normalizeNullable(memo);
    }

    /**
     * 가계부 통화로 기록할 수동 거래 엔티티를 만든다. 호출자가 저장을 수행한다.
     * @throws IllegalArgumentException 금액 또는 필수 표시값이 유효하지 않은 경우.
     */
    public static AccountBookTransaction create(AccountBook accountBook, AccountBookTransactionType type,
            BigDecimal amount, String title, String storeName, String category, LocalDate transactionDate,
            String memo) {
        return new AccountBookTransaction(accountBook, type, amount, title, storeName, category, transactionDate, memo);
    }

    /**
     * 고정 지출에서 월별 처리 이력을 갖는 지출 거래를 만든다.
     * @return 고정 지출 ID와 처리 연·월을 포함한 미저장 거래.
     * @throws IllegalArgumentException 가계부 통화 금액 또는 필수 표시값이 유효하지 않은 경우.
     */
    public static AccountBookTransaction createFromFixedCost(AccountBook accountBook, String title, String storeName,
            String category, BigDecimal amount, LocalDate transactionDate, String memo, Long fixedCostId,
            Integer sourceYear, Integer sourceMonth) {
        AccountBookTransaction transaction = new AccountBookTransaction();

        transaction.accountBook = accountBook;
        transaction.type = AccountBookTransactionType.EXPENSE;
        transaction.title = DomainStringUtil.normalizeRequired(title, "Title is required.");
        transaction.storeName = DomainStringUtil.normalizeNullable(storeName);
        transaction.merchantKey = merchantKey(transaction.storeName);
        transaction.category = DomainStringUtil.normalizeRequired(category, "Category is required.");
        transaction.amount = MoneyAmount.positive(amount, accountBook.getCurrency());
        transaction.transactionDate = transactionDate;
        transaction.memo = DomainStringUtil.normalizeNullable(memo);

        // 수동 거래와 구분하고 같은 비용의 월별 중복 여부를 확인할 원본 식별자를 남긴다.
        transaction.sourceType = AccountBookTransactionSourceType.FIXED_COST;
        transaction.sourceId = fixedCostId;
        transaction.sourceYear = sourceYear;
        transaction.sourceMonth = sourceMonth;

        return transaction;
    }

    /**
     * 수동 편집 값을 기존 거래에 반영한다. 영수증을 환산한 거래의 종류·금액·거래일은 보존한다.
     * @throws IllegalArgumentException 금액·필수 표시값이 유효하지 않거나 환산이 확정된 항목을 바꾸는 경우.
     */
    public void update(AccountBookTransactionType type, BigDecimal amount, String title, String storeName,
            String category, LocalDate transactionDate, String memo) {
        // 확정된 금액·거래일의 변경 요청을 필드 수정 전에 검사한다.
        if (originalAmount != null
                && (this.type != type || this.amount.compareTo(amount) != 0
                        || !this.transactionDate.equals(transactionDate))) {
            throw new IllegalArgumentException(
                    "A receipt transaction's converted amount and date cannot be changed through manual editing.");
        }

        this.type = type;

        // 가계부 통화의 표시 정밀도가 바뀌어도 확정된 환산 금액은 다시 계산하지 않는다.
        if (originalAmount == null)
            this.amount = MoneyAmount.positive(amount, accountBook.getCurrency());

        // 변경된 표시용 점포명을 기준으로 검색용 키도 다시 만든다.
        this.title = DomainStringUtil.normalizeRequired(title, "Title is required.");
        this.storeName = DomainStringUtil.normalizeNullable(storeName);
        this.merchantKey = merchantKey(this.storeName);
        this.category = DomainStringUtil.normalizeRequired(category, "Category is required.");
        this.transactionDate = transactionDate;
        this.memo = DomainStringUtil.normalizeNullable(memo);
    }

    /** 점포명을 비교용 키로 바꾼다. 공백 또는 대시만 남는 경우에는 조회할 키가 없으므로 null을 반환한다. */
    private static String merchantKey(String storeName) {
        if (storeName == null)
            return null;

        // 유니코드 호환 문자를 먼저 통일하고, 소문자화한 뒤 공백과 대시를 같은 구분자로 묶는다.
        String normalized = Normalizer.normalize(storeName, Normalizer.Form.NFKC)
                                    .toLowerCase(Locale.ROOT)
                                    .replaceAll("[\\s\\p{Pd}]+", " ")
                                    .trim();
        return normalized.isEmpty() ? null : normalized;
    }
}
