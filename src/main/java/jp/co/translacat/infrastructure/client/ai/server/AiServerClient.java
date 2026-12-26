package jp.co.translacat.infrastructure.client.ai.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;
import jp.co.translacat.domain.accountbook.analysis.dto.SpendingAnalysisDtos;
import jp.co.translacat.domain.accountbook.analysis.service.SpendingCoachingTransition;
import jp.co.translacat.domain.accountbook.transaction.receipt.service.ReceiptExtractionTransition;
import jp.co.translacat.global.exception.AiServerCommunicationException;
import jp.co.translacat.global.exception.BusinessException;
import jp.co.translacat.infrastructure.client.ai.server.dto.AiReceiptAnalysisOptions;
import jp.co.translacat.infrastructure.client.ai.server.dto.AiReceiptAnalysisResponse;
import jp.co.translacat.infrastructure.client.ai.server.dto.AiReceiptRuntimeIdentity;
import jp.co.translacat.domain.accountbook.common.AccountBookModel;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.time.Duration;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.multipart.MultipartFile;

import java.util.*;

@Slf4j
@Component

public class AiServerClient implements AccountBookModel {
    private final RestClient client;
    private final ObjectMapper objectMapper;
    private final Retry receiptRetry;
    private final CircuitBreaker receiptCircuit;
    private final SpendingCoachingTransition coaching;
    private final ReceiptExtractionTransition receiptExtraction;

    private final GenericAccountBookModelClient genericModel;
    private final String aiServerUrl;
    private final String apiKey;

    @Value("${receipt-runtime.expected-run-id:}") private String expectedReceiptRunId;

    @Value("${receipt-runtime.expected-source-fingerprint:}") private String expectedReceiptSourceFingerprint;

    /** 互換経路と移行経路を組み合わせる。接続設定がなくても家計簿の起動は続ける。 */
    public AiServerClient(ObjectMapper objectMapper, RetryRegistry retries, CircuitBreakerRegistry circuits,
            @Value("${ai-server.url:}") String aiServerUrl, @Value("${ai-server.api-key:}") String apiKey,
            SpendingCoachingTransition coaching, ReceiptExtractionTransition receiptExtraction,
            GenericAccountBookModelClient genericModel) {
        this.aiServerUrl = aiServerUrl;
        this.apiKey = apiKey;
        this.genericModel = genericModel;
        this.objectMapper = objectMapper;
        this.coaching = coaching;
        this.receiptExtraction = receiptExtraction;
        receiptRetry = retries.retry("accountBookReceiptOcr");
        receiptCircuit = circuits.circuitBreaker("accountBookReceiptOcr");
        var transport = new SimpleClientHttpRequestFactory();
        transport.setConnectTimeout(Duration.ofSeconds(10));
        transport.setReadTimeout(Duration.ofSeconds(60));
        this.client = RestClient.builder().requestFactory(transport).defaultHeader("X-API-KEY", apiKey).build();
    }

    /**
     * 汎用モデルに適合する入力には家計簿の助言規則を適用し、対象外の入力は既存の分析 API に送る。
     * 基準を超えた応答や失敗を呼び出し元に伝え、割り込み時はスレッドの状態を復元する。
     */
    @Override
    public SpendingAnalysisDtos.AiResponse callSpendingAnalysis(SpendingAnalysisDtos.AiRequest request) {
        // 기능 전환과 요청 크기는 호출 전에 판정한다. 범용 경로가 시작된 뒤에는 기존 경로를 부르지 않는다.
        return coaching.tryAnalyze(request).orElseGet(() -> callLegacySpendingAnalysis(request));
    }

    // 기존 AI 버전과 호환되는 업무 전용 분석 요청을 전송한다.
    private SpendingAnalysisDtos.AiResponse callLegacySpendingAnalysis(SpendingAnalysisDtos.AiRequest request) {
        // 두 단계 의미 검토의 대기 예산은 이 기능에만 적용한다. 재시도는 하지 않는다.
        requireLegacy();
        long started = System.nanoTime();
        String phase = "BUILD_REQUEST";
        int upstreamStatus = 0;
        try {
            var client = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(10)).build();
            var message =
                    java.net.http.HttpRequest
                            .newBuilder(java.net.URI.create(aiServerUrl + "/api/v1/account-book/spending-analysis"))
                            .timeout(java.time.Duration.ofSeconds(250))
                            .header("Content-Type", "application/json")
                            .header("X-API-KEY", apiKey)
                            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(
                                    objectMapper.writeValueAsString(request)))
                            .build();
            phase = "SEND_REQUEST";
            var response = client.send(message, java.net.http.HttpResponse.BodyHandlers.ofString());
            upstreamStatus = response.statusCode();

            // HTTP 状態とサイズを検証してから解析する。拒否応答や過大な本文は JSON として扱わない。
            phase = "CHECK_RESPONSE";
            if (response.statusCode() != 200 || response.body().length() > 1_000_000) {
                throw new IllegalStateException("Spending analysis response is unavailable");
            }
            phase = "DECODE_RESPONSE";
            return objectMapper.readValue(response.body(), SpendingAnalysisDtos.AiResponse.class);
        } catch (InterruptedException error) {
            logSpendingAnalysisFailure(phase, upstreamStatus, started, error);

            // 処理境界だけを記録し、中断例外ではフラグを戻して呼び出し元が中断を認識できるようにする。
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Spending analysis was interrupted");
        } catch (java.io.IOException error) {
            logSpendingAnalysisFailure(phase, upstreamStatus, started, error);
            throw new IllegalStateException("Spending analysis communication failed");
        } catch (RuntimeException error) {
            logSpendingAnalysisFailure(phase, upstreamStatus, started, error);
            throw error;
        }
    }

    // 分析が失敗した境界・状態・経過時間と例外型だけを記録する。認証情報と要求・応答内容はログに出さない。
    private static void logSpendingAnalysisFailure(String phase, int status, long started, Exception error) {
        // 키·URL·본문·예외 메시지·stacktrace 대신 고정 경계와 클래스명만 남긴다.
        String causeType = error.getCause() == null ? "NONE" : error.getCause().getClass().getSimpleName();
        log.warn("Spending analysis failed: phase={}, upstreamStatus={}, elapsedMs={}, exceptionType={}, causeType={}",
                phase, status, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                error.getClass().getSimpleName(), causeType);
    }

    /**
     * 画像と任意の OCR 設定を送って分析結果を返す。要求前後の稼働識別子が一致しない通常応答は通信例外に変換する。
     */
    public AiReceiptAnalysisResponse callReceiptAnalysis(MultipartFile file, AiReceiptAnalysisOptions options) {
        boolean generic = receiptExtraction.supports(file, options);
        String traceId = UUID.randomUUID().toString();
        AiReceiptRuntimeIdentity preflight = receiptRuntimeIdentity(generic);
        assertExpectedReceiptRuntime(preflight);

        try {
            // 지원하는 OCR 요청만 가계부에서 판정한다. 앞뒤 런타임이 바뀌면 결과를 전달하지 않는다.
            if (generic) {
                var result = receiptExtraction.analyze(file, options, traceId, preflight);
                if (!sameReceiptRuntime(preflight, receiptRuntimeIdentity(true))) {
                    throw new IllegalStateException("Receipt analysis runtime identity changed after preflight.");
                }
                return result;
            }

            // 기존 모드에서는 동기 multipart 본문을 한 번 조립해 같은 추적 ID로 전송한다.
            String url = aiServerUrl + "/api/v1/account-book/receipts/analyze";
            MultiValueMap<String, HttpEntity<?>> body = receiptMultipartBody(file, options, traceId);
            AiReceiptAnalysisResponse response = postReceipt(url, body);

            // 追跡 ID を返さない従来応答には要求の ID を補う。残りの応答は事前に取得した稼働情報と照合する。
            if (response != null
                    && (response.analysisTraceId() == null || response.analysisTraceId().isBlank())) {
                return new AiReceiptAnalysisResponse(response.receipts(), response.receiptCount(), response.warnings(),
                        response.ocrEngine(), response.usedAi(), traceId, response.runtimeIdentity());
            }
            if (response == null || response.runtimeIdentity() == null
                    || !sameReceiptRuntime(preflight, response.runtimeIdentity())) {
                throw new IllegalStateException("Receipt analysis runtime identity changed after preflight.");
            }
            return response;
        } catch (Exception e) {
            log.error("AI Server receipt analysis failed: type={}", e.getClass().getSimpleName());

            throw new AiServerCommunicationException("AI Server Receipt Analysis Error", e);
        }
    }

    // 동기 폼 변환기에 원본 파일명과 일반 텍스트 폼 필드를 전달한다. 옵션을 생략하면 AI의 기본값을 사용한다.
    private MultiValueMap<String, HttpEntity<?>> receiptMultipartBody(
            MultipartFile file, AiReceiptAnalysisOptions options, String traceId) {
        HttpHeaders fileHeaders = new HttpHeaders();
        fileHeaders.setContentDispositionFormData("file", file.getOriginalFilename());
        HttpHeaders textHeaders = new HttpHeaders();
        textHeaders.setContentType(MediaType.TEXT_PLAIN);

        MultiValueMap<String, HttpEntity<?>> body = new LinkedMultiValueMap<>();
        body.add("file", new HttpEntity<Resource>(file.getResource(), fileHeaders));
        body.add("trace_id", new HttpEntity<>(traceId, textHeaders));
        if (options != null) {
            body.add("options", new HttpEntity<>(toJson(options), textHeaders));
        }
        return body;
    }

    // 기존 OCR POST에만 재시도 횟수와 대기 시간을 적용하고 재전송에도 같은 본문과 trace_id를 사용한다.
    private AiReceiptAnalysisResponse postReceipt(String url, MultiValueMap<String, HttpEntity<?>> body) {
        return receiptRetry.executeSupplier(() -> receiptCircuit.executeSupplier(
                () -> client.post()
                        .uri(url)
                        .contentType(MediaType.MULTIPART_FORM_DATA)
                        .body(body)
                        .retrieve()
                        .body(AiReceiptAnalysisResponse.class)));
    }

    /**
     * モード指定なしの公開確認は既存の識別情報を返す。互換先が未構成の場合は、有効な汎用 OCR を使う。
     * 未構成や欠落は従来と同じ事前確認の通信例外で通知する。
     */
    @Override
    public AiReceiptRuntimeIdentity callReceiptRuntimeIdentity() {
        return receiptRuntimeIdentity(!legacyConfigured() && receiptExtraction.isEnabled());
    }

    // 実際に使う処理と同じ接続先で確認し、不完全な稼働情報のまま画像処理を開始しない。
    private AiReceiptRuntimeIdentity receiptRuntimeIdentity(boolean generic) {
        try {
            AiReceiptRuntimeIdentity identity;
            if (generic) {
                identity = genericModel.readReceiptRuntimeIdentity();
            } else {
                requireLegacy();
                identity = client.get().uri(aiServerUrl + "/api/v1/account-book/receipts/runtime-identity")
                        .retrieve().body(AiReceiptRuntimeIdentity.class);
            }
            if (identity == null || blank(identity.runId()) || blank(identity.sourceFingerprint())) {
                throw new IllegalStateException("AI receipt runtime identity is incomplete.");
            }
            return identity;
        } catch (Exception error) {
            throw new AiServerCommunicationException("AI Server Receipt Runtime Preflight Error", error);
        }
    }

    // 機能を呼び出したときにだけ未構成を通知する。
    private void requireLegacy() {
        if (!legacyConfigured()) {
            throw new IllegalStateException("Accountbook legacy AI is not configured");
        }
    }

    private boolean legacyConfigured() {
        return !aiServerUrl.isBlank() && !apiKey.isBlank();
    }

    // 設定済みの起動 ID とソース指紋だけを照合する。設定された期待値と一致しなければ OCR を開始しない。
    private void assertExpectedReceiptRuntime(AiReceiptRuntimeIdentity identity) {
        if (!blank(expectedReceiptRunId) && !expectedReceiptRunId.equals(identity.runId()))
            throw new IllegalStateException("AI receipt runtime run id does not match the launcher.");
        if (!blank(expectedReceiptSourceFingerprint)
                && !expectedReceiptSourceFingerprint.equals(identity.sourceFingerprint()))
            throw new IllegalStateException("AI receipt runtime source fingerprint does not match the launcher.");
    }

    // 要求前後の稼働 ID・ソース指紋・プロセス ID・起動時刻が一致する場合に true を返す。後二つは null 同士も一致する。
    private boolean sameReceiptRuntime(AiReceiptRuntimeIdentity before, AiReceiptRuntimeIdentity after) {
        return before.runId().equals(after.runId())
                && before.sourceFingerprint().equals(after.sourceFingerprint())
                && java.util.Objects.equals(before.processId(), after.processId())
                && java.util.Objects.equals(before.startedAt(), after.startedAt());
    }

    private boolean blank(String value) {
        return value == null || value.isBlank();
    }

    // OCR 設定を送信形式へ変換する。シリアライズできない場合は設定生成エラーとして呼び出し元へ返す。
    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new BusinessException("AI Server 요청 옵션 생성에 실패했습니다.");
        }
    }
}
