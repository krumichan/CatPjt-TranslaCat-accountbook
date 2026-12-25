package jp.co.translacat.infrastructure.core;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.*;

class CoreAccountClientBatchTest {
    private static final String ROOT = "/internal/v1/accountbook/accounts";
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private CoreAccountClient client;
    private volatile int batchStatus = 200;
    private volatile String batchBody;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(ROOT, this::respond);
        server.start();
        client = new CoreAccountClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "book-key");
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    /** 重複した要求 ID を一度だけ送り、Core の応答順に依存しない。 */
    @Test
    void usesOneBatchAndChecksIdSet() {
        batchBody = "[%s,%s]".formatted(account(6), account(5));

        var result = client.getByIds(List.of(5L, 6L, 5L));

        assertThat(result).containsOnlyKeys(5L, 6L);
        assertThat(requests).containsExactly(ROOT + "/0?ids=5&ids=6");
        assertThat(client.getByIds(List.of())).isEmpty();
    }

    /** 旧 Core の 404 と、現行 Core の不完全な成功応答を区別する。 */
    @Test
    void fallsBackForOldCoreAndRejectsIncompleteBatch() {
        batchStatus = 404;
        assertThat(client.getByIds(List.of(5L, 6L))).containsOnlyKeys(5L, 6L);
        assertThat(requests).containsExactly(ROOT + "/0?ids=5&ids=6", ROOT + "/5", ROOT + "/6");

        batchStatus = 200;
        batchBody = "[%s,%s]".formatted(account(5), account(5));
        requests.clear();
        assertThatThrownBy(() -> client.getByIds(List.of(5L, 6L)))
                .isInstanceOf(CoreAccountClient.CoreUnavailable.class);
        assertThat(requests).containsExactly(ROOT + "/0?ids=5&ids=6");
    }

    // テスト用の Core は実際の HTTP 形式とサービスキーだけを照合する。
    private void respond(HttpExchange request) throws IOException {
        try (request) {
            var uri = request.getRequestURI();
            requests.add(uri.toString());
            int status = "book-key".equals(request.getRequestHeaders().getFirst("X-API-KEY")) ? 200 : 403;
            boolean batch = uri.getPath().equals(ROOT + "/0");
            if (status == 200 && batch) {
                status = batchStatus;
            }
            if (status != 200) {
                request.sendResponseHeaders(status, -1);
                return;
            }
            String json = batch ? batchBody : account(Long.parseLong(uri.getPath().substring(ROOT.length() + 1)));
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            request.getResponseHeaders().set("Content-Type", "application/json");
            request.sendResponseHeaders(200, bytes.length);
            request.getResponseBody().write(bytes);
        }
    }

    private static String account(long id) {
        return "{\"id\":%d,\"publicId\":\"TC-%d\",\"username\":\"Member %d\"}".formatted(id, id, id);
    }
}
