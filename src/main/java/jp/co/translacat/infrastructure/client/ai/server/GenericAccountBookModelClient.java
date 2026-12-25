package jp.co.translacat.infrastructure.client.ai.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
    private final String ocrPath;

    /** 既存の AI 用サービスキーを各内部 API に送る。 */
    public GenericAccountBookModelClient(ObjectMapper mapper, @Value("${ai-server.url}") URI url,
            @Value("${ai-server.api-key}") String key,
            @Value("${accountbook.model-execution.ocr-path:/api/v1/camera-translation/ocr}") String ocrPath) {
        var transport = new SimpleClientHttpRequestFactory();
        transport.setConnectTimeout(Duration.ofSeconds(10));
        transport.setReadTimeout(Duration.ofSeconds(240));
        if (!ocrPath.matches("/[A-Za-z0-9/_-]+") || ocrPath.startsWith("//")) {
            throw new IllegalArgumentException("Invalid accountbook OCR path");
        }
        this.client = RestClient.builder().baseUrl(url.toString()).requestFactory(transport)
                .defaultHeader("X-API-KEY", key).build();
        this.mapper = mapper;
        this.ocrPath = ocrPath;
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
        return client.post().uri(path).contentType(type).body(body).exchange((request, response) -> {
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
