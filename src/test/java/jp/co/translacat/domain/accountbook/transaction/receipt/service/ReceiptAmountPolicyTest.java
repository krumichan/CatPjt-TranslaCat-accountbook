package jp.co.translacat.domain.accountbook.transaction.receipt.service;

import jp.co.translacat.domain.accountbook.transaction.receipt.dto.ReceiptPaymentItemDto;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ReceiptAmountPolicyTest {
    private ReceiptPaymentItemDto payment(String type, String amount, String group) {
        return new ReceiptPaymentItemDto(type, new BigDecimal(amount), type, group);
    }

    // 중복된 카드 승인 상세를 한 건으로 계산하고 포인트를 제외한 5,020만 등록 가능하도록 확인한다.
    @Test
    void papasuPointsAndRepeatedCardDetailProduce5020() {
        // 영수증에서 관측한 결제 상세와 금액을 그대로 정책 판정에 전달한다.
        var result = ReceiptAmountPolicy.decide(new BigDecimal("7089"),
                List.of(payment("LOYALTY_POINTS", "2069", null), payment("CREDIT_CARD", "5020", "card-1"),
                        payment("CREDIT_CARD", "5020", "card-1")),
                null, BigDecimal.ZERO);

        // 상태가 확정된 경우와 검토가 필요한 경우를 구분하면서 등록 금액과 경고를 대조한다.
        assertThat(result.status()).isEqualTo("READY");
        assertThat(result.bookAmount()).isEqualByComparingTo("5020");
        assertThat(result.warnings()).contains("DUPLICATE_PAYMENT_DETAIL_COLLAPSED");
        assertThat(result.fingerprint()).matches("[a-f0-9]{64}");
    }

    // 포인트와 카드가 총액과 맞지 않으면 검토 상태로 보내고 등록 금액을 제공하지 않는다.
    @Test
    void mismatchedAllocationCannotBecomeARegistrationAmount() {
        // 영수증에서 관측한 결제 상세와 금액을 그대로 정책 판정에 전달한다.
        var result = ReceiptAmountPolicy.decide(new BigDecimal("7089"),
                List.of(payment("LOYALTY_POINTS", "1000", null), payment("CREDIT_CARD", "5020", null)), null, null);

        // 상태가 확정된 경우와 검토가 필요한 경우를 구분하면서 등록 금액과 경고를 대조한다.
        assertThat(result.status()).isEqualTo("NEEDS_REVIEW");
        assertThat(result.bookAmount()).isNull();
    }

    // 전체 카드 금액으로 표시된 행과 포인트 행에서 실결제 금액을 구한 뒤 보정 사유를 함께 반환한다.
    @Test
    void grossCardHeadingPlusPointsDerivesNetSettlement() {
        // 영수증에서 관측한 결제 상세와 금액을 그대로 정책 판정에 전달한다.
        var result = ReceiptAmountPolicy.decide(new BigDecimal("7089"),
                List.of(payment("CREDIT_CARD", "7089", null), payment("LOYALTY_POINTS", "2069", null)), null, null);

        // 상태가 확정된 경우와 검토가 필요한 경우를 구분하면서 등록 금액과 경고를 대조한다.
        assertThat(result.status()).isEqualTo("READY");
        assertThat(result.bookAmount()).isEqualByComparingTo("5020");
        assertThat(result.warnings()).contains("GROSS_PAYMENT_LINE_REPLACED_BY_NET_SETTLEMENT");
    }

    // 전액 포인트로 처리된 지출은 제외 상태와 0 금액을 함께 반환한다.
    @Test
    void fullPointRedemptionIsExplicitlyExcluded() {
        // 영수증에서 관측한 결제 상세와 금액을 그대로 정책 판정에 전달한다.
        var result = ReceiptAmountPolicy.decide(
                new BigDecimal("1000"), List.of(payment("LOYALTY_POINTS", "1000", null)), null, null);

        // 상태가 확정된 경우와 검토가 필요한 경우를 구분하면서 등록 금액과 경고를 대조한다.
        assertThat(result.status()).isEqualTo("EXCLUDED");
        assertThat(result.bookAmount()).isEqualByComparingTo(BigDecimal.ZERO);
    }

    // 받은 현금과 거스름돈이 주어지면 현금 상세를 중복 합산하지 않고 지급 차액을 사용한다.
    @Test
    void cashTenderedAndChangeOverrideTheTenderedCashObservation() {
        // 영수증에서 관측한 결제 상세와 금액을 그대로 정책 판정에 전달한다.
        var result = ReceiptAmountPolicy.decide(new BigDecimal("9.00"), List.of(payment("CASH", "10.00", null)),
                new BigDecimal("10.00"), new BigDecimal("1.00"));

        // 상태가 확정된 경우와 검토가 필요한 경우를 구분하면서 등록 금액과 경고를 대조한다.
        assertThat(result.status()).isEqualTo("READY");
        assertThat(result.bookAmount()).isEqualByComparingTo("9.00");
        assertThat(result.warnings()).contains("CASH_TENDERED_NOT_DOUBLE_COUNTED");
    }

    // 모호한 지급 수단 때문에 틀린 카드 금액이 환산과 등록 입력으로 넘어가지 않는지 확인한다.
    @Test
    void uncertainAiAllocationCannotRestoreAnIncorrectBookAmount() {
        // 준비: AI가 세전 금액을 포인트로 잘못 분류한 항목을 UNKNOWN으로 전달한다.
        var items = List.of(
                new ReceiptPaymentItemDto("UNKNOWN", new BigDecimal("1080"), "今回買上金額(税抜) 1,080", "points1"),
                payment("CREDIT_CARD", "108", "card2"));

        // 실행: 합계가 맞아도 확정되지 않은 결제 수단을 서버에서 다시 계산한다.
        var result = ReceiptAmountPolicy.decide(new BigDecimal("1188"), items, null, null);

        // 검증: 잘못된 108엔이 환산·등록 가능한 금액으로 복구되지 않는다.
        assertThat(result.status()).isEqualTo("NEEDS_REVIEW");
        assertThat(result.bookAmount()).isNull();
        assertThat(result.warnings()).contains("INVALID_PAYMENT_ALLOCATION");
    }

    // 확인된 카드 금액으로 정정한 경우 이전 오분류와 상관없이 등록할 수 있어야 한다.
    @Test
    void confirmedCardCorrectionCanBeRecalculatedNormally() {
        // 준비 / 실행: 원본 확인 후 정정한 실제 카드 결제 금액을 사용한다.
        var result = ReceiptAmountPolicy.decide(
                new BigDecimal("1188"), List.of(payment("CREDIT_CARD", "1188", null)), null, null);

        // 검증: 과거 오분류와 무관하게 현재의 올바른 지급액을 환산할 수 있다.
        assertThat(result.status()).isEqualTo("READY");
        assertThat(result.bookAmount()).isEqualByComparingTo("1188");
    }
}
