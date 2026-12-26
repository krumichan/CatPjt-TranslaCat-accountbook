package jp.co.translacat.infrastructure.client.ai.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class GenericAccountBookModelClientTest {
    /** 実 HTTP で汎用モデルと互換 OCR の既存ヘッダー、ワイヤ形式、応答の関連付けを確認する。 */
    @Test
    void usesTheExistingJsonAndMultipartContracts() throws Exception {
        // 準備: 固定の合成サービスが受け取った要求本文と経路を別々に記録する。
        var mapper = new ObjectMapper();
        var call = new AtomicReference<String>();
        var ocr = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/model/execute", request -> {
            try (request) {
                call.set(request.getRequestHeaders().getFirst("X-API-KEY")
                        + "|" + new String(request.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                reply(request, """
                        {"output":{"fact":"verified"},"providerCalls":1}
                        """);
            }
        });
        server.createContext("/api/v1/camera-translation/ocr", request -> {
            try (request) {
                ocr.set(request.getRequestHeaders().getFirst("Content-Type")
                        + "|" + new String(request.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                reply(request, """
                        {"schemaVersion":1,"imageId":"trace-1","status":"OK","regions":[
                          {"segmentId":"r1","readingOrder":0,"sourceText":"TOTAL 1230","polygon":[]}],
                         "engine":{"provider":"paddleocr","model":"fixture"}}
                        """);
            }
        });
        server.start();
        try {
            var url = "http://127.0.0.1:" + server.getAddress().getPort();
            var client = new GenericAccountBookModelClient(mapper, url, "sample", "", "",
                    "/api/v1/camera-translation/ocr", "/api/v1/account-book/receipts/runtime-identity");

            // 実行: 範囲内で一度ずつ呼び出し、上限超過は要求の作成時点で除外する。
            var bytes = client.prepare("trace-1", "verify_contract", "Extract a fact.",
                    mapper.createObjectNode().put("text", "hello"), mapper.createObjectNode().put("type", "object"),
                    5000).orElseThrow();
            var response = client.execute(bytes, Fact.class);
            var recognized = client.readReceipt(
                    new MockMultipartFile("image", "proof.jpg", "image/jpeg", new byte[]{1, 2}), "en", "trace-1");

            // 検証: 原文が欠落せず、実行プロファイル、期限、呼び出し回数が既存契約名で送信される。
            assertThat(response.fact()).isEqualTo("verified");
            var message = call.get().split("\\|", 2);
            assertThat(message[0]).isEqualTo("sample");
            var command = mapper.readTree(message[1]);
            assertThat(command.path("maxProviderCalls").asInt()).isEqualTo(1);
            assertThat(command.path("remainingMilliseconds").asInt()).isEqualTo(5000);
            assertThat(command.path("traceId").asText()).isEqualTo("trace-1");
            assertThat(command.path("messages").get(0).path("content").asText()).contains("hello");
            assertThat(ocr.get()).contains("multipart/form-data", "name=\"image\"",
                    "filename=\"proof.jpg\"", "name=\"sourceLanguage\"", "name=\"imageId\"");
            assertThat(recognized.regions()).singleElement().satisfies(line -> assertThat(line.sourceText())
                    .isEqualTo("TOTAL 1230"));
            assertThat(client.prepare("large", "verify_contract", "Extract.",
                    mapper.createObjectNode().put("text", "한".repeat(200_000)), mapper.createObjectNode(), 5000))
                    .isEmpty();
        } finally {
            server.stop(0);
        }
    }

    // 固定の合成 JSON を実 HTTP 応答として返す。
    private static void reply(com.sun.net.httpserver.HttpExchange request, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        request.getResponseHeaders().set("Content-Type", "application/json");
        request.sendResponseHeaders(200, bytes.length);
        request.getResponseBody().write(bytes);
    }

    record Fact(String fact) {}
}
