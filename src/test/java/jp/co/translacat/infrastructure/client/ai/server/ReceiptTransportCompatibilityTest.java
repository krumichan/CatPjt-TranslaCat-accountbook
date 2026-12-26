package jp.co.translacat.infrastructure.client.ai.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryRegistry;
import jp.co.translacat.domain.accountbook.analysis.dto.SpendingAnalysisDtos;
import jp.co.translacat.domain.accountbook.analysis.service.SpendingCoachingTransition;
import jp.co.translacat.domain.accountbook.transaction.receipt.service.ReceiptExtractionTransition;
import jp.co.translacat.global.exception.AiServerCommunicationException;
import jp.co.translacat.infrastructure.client.ai.server.dto.AiReceiptAnalysisOptions;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ReceiptTransportCompatibilityTest {
    private static final String LEGACY_ID = "/api/v1/account-book/receipts/runtime-identity";
    private static final String LEGACY_ANALYSIS = "/api/v1/account-book/receipts/analyze";
    private static final String GENERIC_ID = "/synthetic/receipt-runtime";
    private static final String OCR = "/synthetic/ocr";
    private static final String MODEL = "/internal/v1/model/execute";
    private static final String IDENTITY = """
            {"run_id":"stable","source_fingerprint":"fixture","process_id":41}
            """;
    private static final Pattern UUID_IN_FORM = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final MockMultipartFile file = new MockMultipartFile("file", "receipt.jpg", "image/jpeg", new byte[]{1});
    private final AiReceiptAnalysisOptions options =
            new AiReceiptAnalysisOptions("en", "OCR_WITH_AI", List.of(), List.of(), List.of(), List.of(), List.of());

    /** 汎用専用構成は既存の AI を呼ばず、同じ合計・通貨・日付・状態を維持する。 */
    @Test
    void genericUsesItsOwnIdentityAndPreservesComparableReceiptFacts() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var genericIdentityReads = new AtomicInteger();
        var modelCalls = new AtomicInteger();
        var legacyCalls = new AtomicInteger();
        server.createContext(GENERIC_ID, request -> {
            genericIdentityReads.incrementAndGet();
            reply(request, "generic-key", IDENTITY);
        });
        server.createContext(OCR, request -> ocr(request, false));
        server.createContext(MODEL, request -> {
            modelCalls.incrementAndGet();
            reply(request, "generic-key", """
                    {"providerCalls":1,"output":{"receipts":[{"lineIds":["m","d","t"],"title":"Groceries",
                    "merchant":"MAPLE MARKET","currency":"JPY","date":"2024-02-09","category":"Food",
                    "purchaseTotal":{"value":"1230","lineIds":["t"]},"payments":[]}]}}
                    """);
        });
        server.createContext(LEGACY_ID, request -> reply(request, "legacy-key", IDENTITY));
        server.createContext(LEGACY_ANALYSIS, request -> {
            legacyCalls.incrementAndGet();
            reply(request, "legacy-key", """
                    {"receipts":[{"purchase_total":"1230","detected_currency_code":"JPY",
                     "transaction_date":"2024-02-09","status":"READY"}],
                     "receipt_count":1,"used_ai":true}
                    """);
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            var generic = client("", "", url, "generic-key", true);
            var fromGeneric = generic.callReceiptAnalysis(file, options);
            assertThat(legacyCalls.get()).isZero();
            assertThat(genericIdentityReads.get()).isEqualTo(2);
            assertThat(modelCalls.get()).isEqualTo(1);
            assertThat(generic.callReceiptRuntimeIdentity().runId()).isEqualTo("stable");
            assertThatThrownBy(() -> generic.callReceiptAnalysis(file, options.withAnalysisMode("VISION_FIRST")))
                    .isInstanceOf(AiServerCommunicationException.class);

            // 同じ入力を互換輸送の合成応答と比較する。異なる OCR の警告や追跡 ID は契約上独立する。
            var legacy = client(url, "legacy-key", "", "", false).callReceiptAnalysis(file, options);
            assertThat(legacyCalls.get()).isEqualTo(1);
            assertThat(fromGeneric.receiptCount()).isEqualTo(legacy.receiptCount()).isEqualTo(1);
            assertThat(fromGeneric.usedAi()).isEqualTo(legacy.usedAi()).isTrue();
            var oldItem = legacy.receipts().getFirst();
            var newItem = fromGeneric.receipts().getFirst();
            assertThat(newItem.purchaseTotal()).isEqualTo(oldItem.purchaseTotal());
            assertThat(newItem.detectedCurrencyCode()).isEqualTo(oldItem.detectedCurrencyCode());
            assertThat(newItem.transactionDate()).isEqualTo(oldItem.transactionDate());
            assertThat(newItem.status()).isEqualTo(oldItem.status());
        } finally {
            server.stop(0);
        }
    }

    /** 汎用の稼働識別子が変われば結果を破棄し、互換 API への再送を行わない。 */
    @Test
    void rejectsRuntimeChangesWithoutFallback() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var reads = new AtomicInteger();
        server.createContext(GENERIC_ID, request -> reply(request, "generic-key",
                reads.incrementAndGet() == 1 ? IDENTITY : IDENTITY.replace("stable", "restarted")));
        server.createContext(OCR, request -> ocr(request, true));
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            assertThatThrownBy(() -> client("", "", url, "generic-key", true).callReceiptAnalysis(file, options))
                    .isInstanceOf(AiServerCommunicationException.class)
                    .hasRootCauseMessage("Receipt analysis runtime identity changed after preflight.");
            assertThat(reads.get()).isEqualTo(2);
        } finally {
            server.stop(0);
        }
    }

    /** 専用設定の片側が欠けても、従来の資格情報を別の接続先に送信しない。 */
    @Test
    void partialDedicatedConfigurationCannotBorrowTheLegacyKey() {
        var generic = new GenericAccountBookModelClient(mapper, "http://127.0.0.1:1", "legacy-key",
                "http://127.0.0.1:2", "", OCR, GENERIC_ID);
        assertThatThrownBy(generic::readReceiptRuntimeIdentity)
                .isInstanceOf(IllegalStateException.class).hasMessage("Accountbook model execution is not configured");
    }

    /** 汎用コーチングの成功には互換設定が不要であり、対象外の場合だけ従来の機能エラーを返す。 */
    @Test
    void genericCoachingCanReturnWithNoLegacyConnection() {
        var coaching = mock(SpendingCoachingTransition.class);
        var input = mock(SpendingAnalysisDtos.AiRequest.class);
        var result = mock(SpendingAnalysisDtos.AiResponse.class);
        when(coaching.tryAnalyze(input)).thenReturn(Optional.of(result), Optional.empty());
        var ai = new AiServerClient(mapper, RetryRegistry.ofDefaults(), CircuitBreakerRegistry.ofDefaults(),
                "", "", coaching, mock(ReceiptExtractionTransition.class), null);
        assertThat(ai.callSpendingAnalysis(input)).isSameAs(result);
        assertThatThrownBy(() -> ai.callSpendingAnalysis(input))
                .isInstanceOf(IllegalStateException.class).hasMessage("Accountbook legacy AI is not configured");
    }

    // テストのクライアントはループバックにだけ接続し、外部のモデルや認証情報を使わない。
    private AiServerClient client(String legacyUrl, String legacyKey, String genericUrl, String genericKey,
            boolean enabled) {
        var model = new GenericAccountBookModelClient(mapper, legacyUrl, legacyKey, genericUrl, genericKey,
                OCR, GENERIC_ID);
        return new AiServerClient(mapper, RetryRegistry.ofDefaults(), CircuitBreakerRegistry.ofDefaults(),
                legacyUrl, legacyKey, mock(SpendingCoachingTransition.class),
                new ReceiptExtractionTransition(model, mapper, enabled, "en"), model);
    }

    // フォームの画像識別子を応答に返し、共通 OCR の同一画像照合も実際に通す。
    private static void ocr(HttpExchange request, boolean empty) throws IOException {
        String form = new String(request.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        var id = UUID_IN_FORM.matcher(form);
        if (!id.find()) {
            reply(request, "generic-key", "{}");
            return;
        }
        var regions = empty ? "[]" : """
                [{"segmentId":"m","readingOrder":0,"sourceText":"MAPLE MARKET"},
                 {"segmentId":"d","readingOrder":1,"sourceText":"2024/02/09"},
                 {"segmentId":"t","readingOrder":2,"sourceText":"TOTAL JPY 1,230"}]
                """;
        reply(request, "generic-key", """
                {"schemaVersion":1,"imageId":"%s","status":"%s","regions":%s,"engine":{"provider":"fixture"}}
                """.formatted(id.group(), empty ? "NO_TEXT" : "OK", regions));
    }

    // 接続先と資格情報の組が違う場合は合成サーバーでも必ず拒否する。
    private static void reply(HttpExchange request, String key, String body) throws IOException {
        try (request) {
            if (!key.equals(request.getRequestHeaders().getFirst("X-API-KEY"))) {
                request.sendResponseHeaders(403, -1);
                return;
            }
            request.getRequestBody().readAllBytes();
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            request.getResponseHeaders().set("Content-Type", "application/json");
            request.sendResponseHeaders(200, bytes.length);
            request.getResponseBody().write(bytes);
        }
    }
}
