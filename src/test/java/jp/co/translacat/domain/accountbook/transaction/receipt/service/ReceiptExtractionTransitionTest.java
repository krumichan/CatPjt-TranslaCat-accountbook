package jp.co.translacat.domain.accountbook.transaction.receipt.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.accountbook.transaction.receipt.dto.ReceiptPaymentItemDto;
import jp.co.translacat.infrastructure.client.ai.server.GenericAccountBookModelClient;
import jp.co.translacat.infrastructure.client.ai.server.GenericAccountBookModelClient.OcrEngine;
import jp.co.translacat.infrastructure.client.ai.server.GenericAccountBookModelClient.OcrRegion;
import jp.co.translacat.infrastructure.client.ai.server.GenericAccountBookModelClient.OcrResult;
import jp.co.translacat.infrastructure.client.ai.server.dto.AiReceiptAnalysisOptions;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import java.math.BigDecimal;
import java.util.List;

import static jp.co.translacat.domain.accountbook.transaction.receipt.service.ReceiptExtractionTransition.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

class ReceiptExtractionTransitionTest {
    private final OcrResult ocr = new OcrResult(1, "image", "OK", List.of(
            new OcrRegion("m", 0, "MAPLE MARKET"),
            new OcrRegion("d", 1, "2024/02/09"),
            new OcrRegion("t", 2, "TOTAL JPY 1,230"),
            new OcrRegion("c", 2, "CREDIT CARD 1,000"),
            new OcrRegion("p", 3, "LOYALTY POINTS 230")), new OcrEngine("paddleocr"));

    /** 対象外のモード・形式・言語は既存の分析ルートを使う。 */
    @Test
    void optInLeavesVisionAndUnsupportedOcrOnTheLegacyPath() {
        var model = mock(GenericAccountBookModelClient.class);
        var mapper = new ObjectMapper();
        var receipt = new MockMultipartFile("file", "sample.jpg", "image/jpeg", new byte[] {1});
        var options = new AiReceiptAnalysisOptions("en", "OCR_WITH_AI", List.of(), List.of(), List.of(),
                List.of(), List.of());
        var enabled = new ReceiptExtractionTransition(model, mapper, true, "en");

        assertThat(enabled.supports(receipt, options)).isTrue();
        assertThat(enabled.supports(receipt, options.withAnalysisMode("VISION_FIRST"))).isFalse();
        assertThat(enabled.supports(new MockMultipartFile("file", "x.webp", "image/webp", new byte[] {1}),
                options)).isFalse();
        assertThat(new ReceiptExtractionTransition(model, mapper, false, "en").supports(receipt, options)).isFalse();
    }

    /** 金額の照合後もポイント控除と同一 OCR 根拠の重複排除は金額ポリシーが決める。 */
    @Test
    void verifiedFactsUseTheLedgerAmountPolicy() {
        var card = new Payment("CREDIT_CARD", new Money("1000", List.of("c")));
        var points = new Payment("LOYALTY_POINTS", new Money("230", List.of("p")));
        var extraction = new Extraction(List.of(receipt(new Money("1230", List.of("t")),
                List.of(card, card, points))));

        var result = checkedItems(extraction, ocr).getFirst();
        var payments = result.paymentBreakdown().stream().map(payment -> new ReceiptPaymentItemDto(
                payment.paymentType(), new BigDecimal(payment.amount()), payment.evidence(),
                payment.duplicateGroup())).toList();
        var decision = ReceiptAmountPolicy.decide(new BigDecimal(result.purchaseTotal()), payments, null, null);

        assertThat(result.bookAmount()).isNull();
        assertThat(result.status()).isEqualTo("READY");
        assertThat(result.transactionDate()).isEqualTo("2024-02-09");
        assertThat(decision.bookAmount()).isEqualByComparingTo("1000");
        assertThat(decision.warnings()).contains("DUPLICATE_PAYMENT_DETAIL_COLLAPSED");
    }

    /** 実際の合計行にない金額や別レシートの根拠は確定させない。 */
    @Test
    void unverifiedTotalCannotBecomeRegistrable() {
        var bad = receipt(new Money("1300", List.of("t")), List.of());
        var mismatched = receipt(new Money("1000", List.of("c")), List.of());

        for (var fact : List.of(bad, mismatched)) {
            assertThat(checkedItems(new Extraction(List.of(fact)), ocr)).singleElement().satisfies(item -> {
                assertThat(item.status()).isEqualTo("NEEDS_REVIEW");
                assertThat(item.purchaseTotal()).isNull();
                assertThat(item.warnings()).contains("OCR_AMOUNT_EVIDENCE_UNVERIFIED");
            });
        }
        assertThatThrownBy(() -> checkedItems(new Extraction(List.of(bad, bad)), ocr))
                .isInstanceOf(IllegalStateException.class);
    }

    /** 根拠のない通貨と日付が送られても登録可能にしない。 */
    @Test
    void rejectsUnobservedConversionInputs() {
        var fact = new Facts(List.of("m", "d", "t"), "Groceries", "MAPLE MARKET", "USD", "2025-02-09",
                null, "Food", new Money("1230", List.of("t")), null, null, List.of());
        assertThat(checkedItems(new Extraction(List.of(fact)), ocr)).singleElement().satisfies(item -> {
            assertThat(item.status()).isEqualTo("NEEDS_REVIEW");
            assertThat(item.detectedCurrencyCode()).isNull();
            assertThat(item.transactionDate()).isNull();
        });
    }

    private static Facts receipt(Money total, List<Payment> payments) {
        return new Facts(List.of("m", "d", "t", "c", "p"), "Groceries", "MAPLE MARKET", "JPY", "2024-02-09",
                null, "Food", total, null, null, payments);
    }
}
