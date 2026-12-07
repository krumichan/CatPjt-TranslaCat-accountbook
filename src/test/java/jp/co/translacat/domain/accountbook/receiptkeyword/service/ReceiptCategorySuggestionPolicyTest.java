package jp.co.translacat.domain.accountbook.receiptkeyword.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ReceiptCategorySuggestionPolicyTest {
    // 既存分類の表記と既定の分類名を優先し、大文字・小文字の違いだけで分類候補を増やさない。
    @Test
    void canonicalizesExistingAndDefaultNamesWithoutInventingDuplicates() {
        assertThat(ReceiptCategorySuggestionPolicy.resolve(
                           "food", "matched items", List.of("Food"), List.of("식비", "기타")))
                // 一致した既存名の表記を使い、選択理由と警告の有無も確認する。
                .satisfies(result -> {
                    assertThat(result.name()).isEqualTo("Food");
                    assertThat(result.source()).isEqualTo("EXISTING");
                    assertThat(result.warnings()).isEmpty();
                });

        // 既存の候補が一致しないときだけ既定分類として扱い、新規登録には分類しない。
        assertThat(ReceiptCategorySuggestionPolicy.resolve(
                           "식비", "prepared food", List.of("Food"), List.of("식비", "기타")))
                .satisfies(result -> {
                    assertThat(result.name()).isEqualTo("식비");
                    assertThat(result.source()).isEqualTo("DEFAULT");
                });
    }

    // 安全な新規名は確認候補として保持し、空や改行などがある候補は既定の分類と専用警告に切り替える。
    @Test
    void preservesSafeNewSuggestionButFallsBackForMissingOrUnsafeNames() {
        assertThat(ReceiptCategorySuggestionPolicy.resolve(
                           "반려동물", "pet supplies", List.of("Food"), List.of("식비", "기타")))
                .satisfies(result -> {
                    assertThat(result.name()).isEqualTo("반려동물");
                    assertThat(result.source()).isEqualTo("NEW");
                    assertThat(result.warnings()).containsExactly("CATEGORY_NEW_SUGGESTION");
                });

        // 有効な提案が保持されるケースを確かめてから、欠損・制御文字・意味のない記号を別々に試す。
        for (String unsafe : new String[] {null, "   ", "bad\nname", "---"}) {
            assertThat(ReceiptCategorySuggestionPolicy.resolve(unsafe, null, List.of("Food"), List.of("식비", "기타")))
                    // 分類できない各入力は同じ既定候補と専用の警告へ収束する。
                    .satisfies(result -> {
                        assertThat(result.name()).isEqualTo("기타");
                        assertThat(result.source()).isEqualTo("FALLBACK");
                        assertThat(result.warnings()).containsExactly("CATEGORY_FALLBACK_USED");
                    });
        }
    }
}
