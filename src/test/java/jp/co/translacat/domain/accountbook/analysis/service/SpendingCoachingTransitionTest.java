package jp.co.translacat.domain.accountbook.analysis.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.accountbook.analysis.dto.SpendingAnalysisDtos.*;
import jp.co.translacat.domain.accountbook.analysis.service.SpendingCoachingTransition.Draft;
import jp.co.translacat.domain.accountbook.analysis.service.SpendingCoachingTransition.Hint;
import jp.co.translacat.infrastructure.client.ai.server.GenericAccountBookModelClient;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SpendingCoachingTransitionTest {
    /** 기능을 켜면 생성과 검토를 실행하고, 전송 전에 크기가 맞지 않으면 기존 경로에 넘긴다. */
    @Test
    void routesOnlyEnabledFittingRequestsToDraftAndReview() {
        var model = mock(GenericAccountBookModelClient.class);
        var mapper = new ObjectMapper().findAndRegisterModules();
        var rows = List.of(tx("tx-1", 2, "カフェラテ", "식비", "음료 한 잔"),
                tx("tx-2", 3, "カフェラテ", "식비", "음료 한 잔"));
        var input = request(rows, false);
        assertThat(new SpendingCoachingTransition(model, mapper, false).tryAnalyze(input)).isEmpty();
        verifyNoInteractions(model);

        var transition = new SpendingCoachingTransition(model, mapper, true);
        when(model.prepare(anyString(), eq("accountbook_coaching_draft"), anyString(), any(), any(), anyLong()))
                .thenReturn(Optional.empty());
        assertThat(transition.tryAnalyze(input)).isEmpty();
        verify(model, never()).execute(any(), any());

        byte[] command = {1};
        when(model.prepare(anyString(), anyString(), anyString(), any(), any(), anyLong()))
                .thenReturn(Optional.of(command));
        when(model.execute(command, Draft.class)).thenReturn(new Draft(List.of(hint("tx-1", "tx-2"))));

        assertThat(transition.tryAnalyze(input).orElseThrow().findings()).hasSize(1);
        verify(model, times(2)).execute(command, Draft.class);
        verify(model).prepare(anyString(), eq("accountbook_coaching_review"), anyString(), any(), any(), anyLong());
    }

    /** 기존 AI 보호비용 두 사례와 Java 의료 분류를 가계부에서 제외한다. */
    @Test
    void keepsProtectedPurchasesOutOfGenericAdvice() {
        for (var protectedItem : List.of(
                tx("tx-1", 2, "Coursera", "일반", "수강 교재"),
                tx("tx-1", 2, "Book", "仕事用", "구체 설명"),
                tx("tx-1", 2, "Travel", "healthcare", "구체 설명"))) {
            var other = tx("tx-2", 3, "Shop", "일반", "구체 설명");
            var result = SpendingCoachingTransition.finalizeDraft(new Draft(List.of(hint("tx-1", "tx-2"))),
                    request(List.of(protectedItem, other), false),
                    Map.of("tx-1", protectedItem, "tx-2", other), Map.of());
            assertThat(result.findings()).isEmpty();
        }
    }

    /** 모델의 제안 종류만 장부 계산에 전달하며, 표본이 부분적이면 절감 제안의 금액이 비어 있다. */
    @Test
    void emitsOnlyGroundedHintsAndRejectsUnseenReviewReferences() {
        var first = tx("tx-1", 2, "カフェラテ", "식비", "음료 한 잔");
        var second = tx("tx-2", 3, "カフェラテ", "식비", "음료 한 잔");
        var rows = List.of(first, second);
        var current = Map.of("tx-1", first, "tx-2", second);
        var draft = new Draft(List.of(hint("tx-1", "tx-2")));

        var full = SpendingCoachingTransition.finalizeDraft(draft, request(rows, false), current, Map.of());
        var partial = SpendingCoachingTransition.finalizeDraft(draft, request(rows, true), current, Map.of());

        assertThat(full.findings()).singleElement().satisfies(item -> {
            assertThat(item.reason()).contains("2024-02-02");
            assertThat(item.savings().kind()).isEqualTo("DRINK_REPLACEMENT");
            assertThat(item.savings().lower()).isNull();
            assertThat(item.savingsTransactionRefs()).containsExactly("tx-1");
        });
        assertThat(partial.findings()).singleElement().satisfies(item -> assertThat(item.savings()).isNull());
        assertThatThrownBy(() -> SpendingCoachingTransition.finalizeDraft(
                new Draft(List.of(hint("tx-1", "tx-9"))), request(rows, false), current, Map.of()))
                .isInstanceOf(IllegalStateException.class);
    }

    private static Hint hint(String first, String second) {
        return new Hint("음료", first + "와 다른 날의 구매를 비교합니다.", "반복 구매입니다.", "선택 음료를 바꿉니다.",
                "같은 종류의 음료에만 적용합니다.", List.of(first, second), List.of(), List.of(first),
                "DRINK_REPLACEMENT", null);
    }

    private static AiTransaction tx(String ref, int day, String title, String category, String memo) {
        return new AiTransaction(ref, LocalDate.of(2024, 2, day), title, "Shop", category, memo, "1000", null);
    }

    private static AiRequest request(List<AiTransaction> transactions, boolean partial) {
        return new AiRequest(PeriodType.MONTHLY, 2024, 2, "ko", "JPY", 0, LocalDate.of(2024, 2, 1),
                LocalDate.of(2024, 3, 1), "2000", transactions.size(),
                new Coverage(2, partial ? 3 : 2, partial, null), null, null, transactions);
    }
}
