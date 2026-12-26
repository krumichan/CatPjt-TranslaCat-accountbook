package jp.co.translacat.infrastructure.client.ai.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.infrastructure.client.ai.server.dto.AiReceiptRuntimeIdentity;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.multipart.MultipartFile;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** AI の汎用モデル実行と共通 OCR の HTTP 契約を扱う。業務上の判定は呼び出し元が行う。 */
@Component
public class GenericAccountBookModelClient {
    private static final int MAX_MODEL_REQUEST_BYTES = 500_000;
    private static final int MAX_RESPONSE_BYTES = 1_000_000;
    private static final int MAX_MESSAGE_LENGTH = 100_000;
    private static final int MAX_MESSAGES = 30;
    private final RestClient client;
    private final ObjectMapper mapper;
    private final RestClient identityClient;
    private final String ocrPath;
    private final String runtimeIdentityPath;
    private final String url;
    private final String key;

    /**
     * 専用 URL・キーの指定がなければ従来の接続設定を使う。片側だけの指定では資格情報を混ぜない。
     * 接続先と経路の検証は機能呼び出し時に行い、他の家計簿機能の起動を妨げない。
     */
    public GenericAccountBookModelClient(ObjectMapper mapper,
            @Value("${ai-server.url:}") String legacyUrl,
            @Value("${ai-server.api-key:}") String legacyKey,
            @Value("${accountbook.model-execution.url:}") String dedicatedUrl,
            @Value("${accountbook.model-execution.api-key:}") String dedicatedKey,
            @Value("${accountbook.model-execution.ocr-path:/api/v1/camera-translation/ocr}") String ocrPath,
            @Value("${accountbook.model-execution.receipt-runtime-identity-path:"
                    + "/api/v1/account-book/receipts/runtime-identity}") String runtimeIdentityPath) {
        this.client = client(Duration.ofSeconds(240));
        this.identityClient = client(Duration.ofSeconds(60));
        this.mapper = mapper;
        this.ocrPath = ocrPath;
        this.runtimeIdentityPath = runtimeIdentityPath;

        // 片方の資格情報を別の接続先へ転送しない。
        boolean dedicated = !dedicatedUrl.isBlank() || !dedicatedKey.isBlank();
        this.url = dedicated ? dedicatedUrl : legacyUrl;
        this.key = dedicated ? dedicatedKey : legacyKey;
    }

    /** 汎用処理と同じ接続先から稼働情報を読み、OCR 前後の照合に使う。 */
    public AiReceiptRuntimeIdentity readReceiptRuntimeIdentity() {
        return identityClient.get().uri(requestUri(runtimeIdentityPath)).header("X-API-KEY", key)
                .retrieve().body(AiReceiptRuntimeIdentity.class);
    }

    // 前後確認には既存の待ち時間を維持し、OCR・モデルとは別の読み取り予算を適用する。
    private static RestClient client(Duration readTimeout) {
        var transport = new SimpleClientHttpRequestFactory();
        transport.setConnectTimeout(Duration.ofSeconds(10));
        transport.setReadTimeout(readTimeout);
        return RestClient.builder().requestFactory(transport).build();
    }

    /** 既存の入力全体が汎用契約に収まる場合だけ、ネットワーク呼び出し前に要求を作る。 */
    public Optional<byte[]> prepare(String traceId, String task, String instructions, JsonNode payload,
            JsonNode schema, long remainingMilliseconds) {
        var messages = messages(payload.toString());
        if (messages.size() > MAX_MESSAGES || remainingMilliseconds < 1) {
            return Optional.empty();
        }
        try {
            var command = new Command(traceId, instructions, messages, "MINI", "low", "medium", 8192,
                    remainingMilliseconds, 1, schema, task, true, task);
            byte[] bytes = mapper.writeValueAsBytes(command);
            return bytes.length <= MAX_MODEL_REQUEST_BYTES ? Optional.of(bytes) : Optional.empty();
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Cannot encode accountbook model input", error);
        }
    }

    /** 一度だけモデルを呼び出して構造化された出力を読む。応答不正時も自動再送しない。 */
    public <T> T execute(byte[] command, Class<T> type) {
        JsonNode envelope = post("/internal/v1/model/execute", MediaType.APPLICATION_JSON, command);
        JsonNode output = envelope.path("output");
        if (envelope.path("providerCalls").asInt(-1) != 1 || !output.isObject()) {
            throw new IllegalStateException("Invalid accountbook model response");
        }
        return decode(output, type);
    }

    /** JPEG/PNG の原本を OCR に送信し、同じ画像の共通座標版 v1 だけを受理する。 */
    public OcrResult readReceipt(MultipartFile file, String language, String imageId) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(file.getContentType()));
        headers.setContentDispositionFormData("image", file.getOriginalFilename());
        var parts = new LinkedMultiValueMap<String, Object>();
        parts.add("image", new HttpEntity<>(file.getResource(), headers));
        parts.add("imageId", imageId);
        parts.add("sourceLanguage", language);

        var result = decode(post(ocrPath, MediaType.MULTIPART_FORM_DATA, parts), OcrResult.class);
        if (result.schemaVersion() != 1 || !imageId.equals(result.imageId()) || result.regions() == null
                || result.engine() == null || result.engine().provider() == null) {
            throw new IllegalStateException("Invalid accountbook OCR response");
        }
        return result;
    }

    // 中継先の状態と本文サイズを確認してから JSON を解釈する。外部の本文は上位エラーに含めない。
    private JsonNode post(String path, MediaType type, Object body) {
        return client.post().uri(requestUri(path)).header("X-API-KEY", key)
                .contentType(type).body(body).exchange((request, response) -> {
            if (response.getStatusCode().value() != 200) {
                throw new IllegalStateException("Accountbook model execution HTTP " + response.getStatusCode().value());
            }
            byte[] bytes = response.getBody().readNBytes(MAX_RESPONSE_BYTES + 1);
            if (bytes.length > MAX_RESPONSE_BYTES) {
                throw new IllegalStateException("Accountbook model response exceeds limit");
            }
            return mapper.readTree(bytes);
        });
    }

    // 機能を呼び出した時点でだけ設定を確認する。設定値はエラーメッセージに含めない。
    private URI requestUri(String path) {
        if (url.isBlank() || key.isBlank()) {
            throw new IllegalStateException("Accountbook model execution is not configured");
        }
        if (!path.matches("/[A-Za-z0-9/_-]+") || path.startsWith("//")) {
            throw new IllegalStateException("Invalid accountbook model path");
        }
        try {
            var origin = URI.create(url);
            if (origin.getHost() == null || origin.getUserInfo() != null || origin.getRawQuery() != null
                    || origin.getRawFragment() != null
                    || !("http".equalsIgnoreCase(origin.getScheme()) || "https".equalsIgnoreCase(origin.getScheme()))) {
                throw new IllegalArgumentException();
            }
            return URI.create((url.endsWith("/") ? url.substring(0, url.length() - 1) : url) + path);
        } catch (IllegalArgumentException error) {
            throw new IllegalStateException("Invalid accountbook model URL");
        }
    }

    // 分割順を維持し、文字境界でサロゲート対を割らない。
    private static List<Message> messages(String payload) {
        var result = new ArrayList<Message>();
        for (int start = 0; start < payload.length();) {
            int end = Math.min(start + MAX_MESSAGE_LENGTH, payload.length());
            if (end < payload.length() && Character.isHighSurrogate(payload.charAt(end - 1))) {
                end--;
            }
            result.add(new Message("user", payload.substring(start, end)));
            start = end;
        }
        return result;
    }

    // デシリアライズ失敗を固定エラーに変え、モデル出力を例外本文に残さない。
    private <T> T decode(JsonNode node, Class<T> type) {
        try {
            return mapper.treeToValue(node, type);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid accountbook execution payload");
        }
    }

    private record Message(String role, String content) {}
    private record Command(String traceId, String instructions, List<Message> messages, String tier,
            String reasoningEffort, String verbosity, int maxOutputTokens, long remainingMilliseconds,
            int maxProviderCalls, JsonNode responseSchema, String schemaName, boolean strict, String taskName) {}

    /** 共通 OCR v1 の画像照合、状態、領域、実行エンジン。 */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record OcrResult(int schemaVersion, String imageId, String status, List<OcrRegion> regions, OcrEngine engine) {}

    /** OCR 領域の原文と順序。 */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record OcrRegion(String segmentId, int readingOrder, String sourceText) {}

    /** 公開プレビューに表示する OCR 提供者。 */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record OcrEngine(String provider) {}
}
