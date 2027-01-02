package jp.co.translacat.infrastructure.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import jp.co.translacat.domain.accountbook.lifecycle.AccountBookWriteGuard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DefaultTransactionStatus;

class CoreCallMaintenanceTest {
    private static final String SESSION = "/internal/v1/auth/session";
    private static final String ACCOUNTS = "/internal/v1/accountbook/accounts";
    private static final String NOTIFICATIONS = "/internal/v1/accountbook/analysis-notifications";
    private static final long JOB = 7421;
    @TempDir
    Path directory;
    private HttpServer server;
    private ExecutorService caller;
    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;
    private URI core;

    /** ループバック HTTP と、通知のコミットを確認できる合成 MySQL 互換 DB を用意する。 */
    @BeforeEach
    void startFixture() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        core = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        caller = Executors.newSingleThreadExecutor();
        dataSource = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
                "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE account_book_identity_guard (user_id BIGINT PRIMARY KEY)");
        jdbc.execute("CREATE TABLE account_book_deletion_operation (user_id BIGINT PRIMARY KEY)");
        jdbc.execute("CREATE TABLE account_book (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL)");
        jdbc.execute("CREATE TABLE account_book_closure (account_book_id BIGINT PRIMARY KEY)");
        jdbc.execute("""
                CREATE TABLE account_book_analysis_notification (
                    job_id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, account_book_id BIGINT NOT NULL,
                    period_start DATE NOT NULL, period_end_exclusive DATE NOT NULL
                )
                """);
        jdbc.update("INSERT INTO account_book VALUES (71, 41)");
    }

    /** HTTP と呼び出しスレッドを試験ごとに止める。 */
    @AfterEach
    void stopFixture() {
        server.stop(0);
        caller.shutdownNow();
    }

    /** 停止前の同期応答は完了し、後続の四契約だけを既存の依存エラーにする。 */
    @Test
    void existingCoreResponseCompletesAndNewRequestsWaitForResume() throws Exception {
        var maintenance = enabled();
        var client = new CoreAccountClient(core, "fixture", maintenance);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        server.createContext(SESSION, exchange -> {
            calls.incrementAndGet();
            entered.countDown();
            waitFor(release);
            json(exchange, "{\"userId\":41,\"authority\":\"ROLE_USER\"}");
        });

        var accepted = caller.submit(() -> client.authenticate("Bearer sample"));
        try {
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            pause();
            maintenance.publishStatus();
            assertThat(Files.readString(directory.resolve("status")))
                    .contains("mode=PAUSED\n", "coreInFlight=1\n", "outboxPending=UNKNOWN\n");
            assertThatThrownBy(() -> client.authenticate("Bearer sample")).isInstanceOf(CoreAccountClient.CoreUnavailable.class);
            assertThatThrownBy(() -> client.getById(41L)).isInstanceOf(CoreAccountClient.CoreUnavailable.class);
            assertThatThrownBy(() -> client.findByPublicId("fixture")).isInstanceOf(CoreAccountClient.CoreUnavailable.class);
            assertThatThrownBy(() -> client.isActive(41)).isInstanceOf(CoreAccountClient.CoreUnavailable.class);
        } finally {
            release.countDown();
        }

        assertThat(accepted.get(5, TimeUnit.SECONDS).id()).isEqualTo(41);
        maintenance.publishStatus();
        assertThat(Files.readString(directory.resolve("status")))
                .contains("mode=PAUSED\n", "coreInFlight=0\n", "outboxPending=0\n");
        assertThat(calls.get()).isEqualTo(1);
        Files.delete(directory.resolve("pause"));
        assertThat(client.authenticate("Bearer sample").id()).isEqualTo(41);
        assertThat(calls.get()).isEqualTo(2);
    }

    /** 受理済み一件を DB まで確定させ、同じバッチの後続は解除まで送らない。 */
    @Test
    void relayCommitsAcceptedJobThenPausesTheRestOfTheBatch() throws Exception {
        enqueue(JOB);
        enqueue(JOB + 1);
        var maintenance = enabled();
        var relay = relay(maintenance, new DataSourceTransactionManager(dataSource));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var key = new AtomicReference<String>();
        server.createContext(NOTIFICATIONS, exchange -> {
            key.set(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            if (calls.incrementAndGet() == 1) {
                entered.countDown();
                waitFor(release);
            }
            finish(exchange, 204);
        });

        var accepted = caller.submit(relay::deliver);
        try {
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(Files.readAllBytes(directory.resolve("notification-unresolved"))).isEmpty();
            pause();
            relay.deliver();
            assertThat(calls.get()).isEqualTo(1);
        } finally {
            release.countDown();
        }

        accepted.get(5, TimeUnit.SECONDS);
        assertThat(key.get()).isEqualTo("accountbook-analysis-" + JOB);
        assertThat(pending()).isEqualTo(JOB + 1);
        maintenance.publishStatus();
        assertThat(Files.readString(directory.resolve("status")))
                .contains("notificationInFlight=0\n", "notificationFence=ABSENT\n", "outboxPending=1\n");
        Files.delete(directory.resolve("pause"));
        relay.deliver();
        assertThat(calls.get()).isEqualTo(2);
        assertThat(key.get()).isEqualTo("accountbook-analysis-" + (JOB + 1));
        assertThat(pending()).isNull();
    }

    /** Core の受付後に DB が確定しない場合、再起動・解除後も自動で再送しない。 */
    @Test
    void ambiguousCommitKeepsTheOriginalJobAndBlocksAutoreplayAfterRestart() throws Exception {
        enqueue(JOB);
        var maintenance = enabled();
        var calls = new AtomicInteger();
        var key = new AtomicReference<String>();
        server.createContext(NOTIFICATIONS, exchange -> {
            key.set(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            calls.incrementAndGet();
            finish(exchange, 204);
        });
        var failing = new DataSourceTransactionManager(dataSource) {
            @Override
            protected void doCommit(DefaultTransactionStatus status) {
                throw new TransactionSystemException("synthetic commit failure");
            }
        };
        failing.setRollbackOnCommitFailure(true);

        assertThatThrownBy(() -> relay(maintenance, failing).deliver()).isInstanceOf(TransactionSystemException.class);
        assertThat(pending()).isEqualTo(JOB);
        assertThat(key.get()).isEqualTo("accountbook-analysis-" + JOB);
        assertThat(Files.readAllBytes(directory.resolve("notification-unresolved"))).isEmpty();
        pause();

        var restarted = enabled();
        restarted.publishStatus();
        assertThat(Files.readString(directory.resolve("status")))
                .contains("notificationInFlight=0\n", "notificationFence=PRESENT\n", "outboxPending=1\n");
        Files.delete(directory.resolve("pause"));
        relay(restarted, new DataSourceTransactionManager(dataSource)).deliver();
        assertThat(calls.get()).isEqualTo(1);
        assertThat(pending()).isEqualTo(JOB);
    }

    /** HTTP 障害でも、停止機能が有効な場合は同じ待機行と不確定マーカーを残す。 */
    @Test
    void uncertainHttpResultIsNeverSentAgainByTheEnabledRelay() throws Exception {
        enqueue(JOB);
        var calls = new AtomicInteger();
        server.createContext(NOTIFICATIONS, exchange -> {
            calls.incrementAndGet();
            finish(exchange, 503);
        });
        var relay = relay(enabled(), new DataSourceTransactionManager(dataSource));
        relay.deliver();
        relay.deliver();
        assertThat(calls.get()).isEqualTo(1);
        assertThat(pending()).isEqualTo(JOB);
        assertThat(directory.resolve("notification-unresolved")).exists();
    }

    /** 未設定の標準実行は、失敗した通知を従来と同じジョブ ID で再試行する。 */
    @Test
    void disabledModeKeepsExistingRetryAndIdentity() throws Exception {
        enqueue(JOB);
        var calls = new AtomicInteger();
        var key = new AtomicReference<String>();
        server.createContext(NOTIFICATIONS, exchange -> {
            key.set(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            finish(exchange, calls.incrementAndGet() == 1 ? 503 : 204);
        });
        var relay = relay(new CoreCallMaintenance("", jdbc), new DataSourceTransactionManager(dataSource));

        relay.deliver();
        assertThat(pending()).isEqualTo(JOB);
        relay.deliver();
        assertThat(calls.get()).isEqualTo(2);
        assertThat(key.get()).isEqualTo("accountbook-analysis-" + JOB);
        assertThat(pending()).isNull();
        assertThat(directory.resolve("notification-unresolved")).doesNotExist();
    }

    /** 停止前に受け付けた一括応答は完了し、停止中の新規一括照会は送らない。 */
    @Test
    void acceptedBatchFinishesAndPausedGetByIdsDoesNotCallCore() throws Exception {
        var maintenance = enabled();
        var client = new CoreAccountClient(core, "fixture", maintenance);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var requests = new CopyOnWriteArrayList<String>();
        server.createContext(ACCOUNTS, exchange -> {
            requests.add(exchange.getRequestURI().toString());
            entered.countDown();
            waitFor(release);
            json(exchange, "[" + account(41) + "]");
        });

        var accepted = caller.submit(() -> client.getByIds(List.of(41L)));
        try {
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            pause();
            assertThat(client.getByIds(List.of())).isEmpty();
            assertThatThrownBy(() -> client.getByIds(List.of(42L)))
                    .isInstanceOf(CoreAccountClient.CoreUnavailable.class);
            assertThat(requests).containsExactly(ACCOUNTS + "/0?ids=41");
        } finally {
            release.countDown();
        }

        assertThat(accepted.get(5, TimeUnit.SECONDS)).containsOnlyKeys(41L);
        Files.delete(directory.resolve("pause"));
        assertThat(client.getByIds(List.of(41L))).containsOnlyKeys(41L);
        assertThat(requests).containsExactly(ACCOUNTS + "/0?ids=41", ACCOUNTS + "/0?ids=41");
    }

    /** 旧 Core の 404/405 を受理しても、停止後の単件フォールバックは新規に開始しない。 */
    @ParameterizedTest
    @ValueSource(ints = {404, 405})
    void pauseBeforeLegacyResponseStopsFallbackRequests(int oldCoreStatus) throws Exception {
        var client = new CoreAccountClient(core, "fixture", enabled());
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var requests = new CopyOnWriteArrayList<String>();
        server.createContext(ACCOUNTS, exchange -> {
            requests.add(exchange.getRequestURI().getPath());
            if (exchange.getRequestURI().getPath().equals(ACCOUNTS + "/0")) {
                entered.countDown();
                waitFor(release);
                finish(exchange, oldCoreStatus);
            } else {
                json(exchange, account(41));
            }
        });

        var accepted = caller.submit(() -> client.getByIds(List.of(41L)));
        try {
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            pause();
        } finally {
            release.countDown();
        }

        assertThatThrownBy(() -> accepted.get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(CoreAccountClient.CoreUnavailable.class);
        assertThat(requests).containsExactly(ACCOUNTS + "/0");
        Files.delete(directory.resolve("pause"));
        assertThat(client.getByIds(List.of(41L))).containsOnlyKeys(41L);
        assertThat(requests).containsExactly(ACCOUNTS + "/0", ACCOUNTS + "/0", ACCOUNTS + "/41");
    }

    /** 送信済みの単件応答は処理し、同じフォールバックの後続は保留する。 */
    @Test
    void pauseDuringSingleFallbackDoesNotSendTheNextAccount() throws Exception {
        var client = new CoreAccountClient(core, "fixture", enabled());
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var requests = new CopyOnWriteArrayList<String>();
        server.createContext(ACCOUNTS, exchange -> {
            String path = exchange.getRequestURI().getPath();
            requests.add(path);
            if (path.equals(ACCOUNTS + "/0")) {
                finish(exchange, 404);
                return;
            }
            long id = Long.parseLong(path.substring(ACCOUNTS.length() + 1));
            if (id == 41) {
                entered.countDown();
                waitFor(release);
            }
            json(exchange, account(id));
        });

        var accepted = caller.submit(() -> client.getByIds(List.of(41L, 42L)));
        try {
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            pause();
        } finally {
            release.countDown();
        }

        assertThatThrownBy(() -> accepted.get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(CoreAccountClient.CoreUnavailable.class);
        assertThat(requests).containsExactly(ACCOUNTS + "/0", ACCOUNTS + "/41");
    }

    /** 最初の上限分を受け取っても、停止後に残りのチャンクを送ったり部分結果を返したりしない。 */
    @Test
    void pauseBetweenChunksStopsTheRemainingBatchRequest() throws Exception {
        var client = new CoreAccountClient(core, "fixture", enabled());
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var requests = new AtomicInteger();
        var ids = LongStream.rangeClosed(1, 101).boxed().toList();
        var firstChunk = LongStream.rangeClosed(1, 100).mapToObj(CoreCallMaintenanceTest::account)
                .collect(Collectors.joining(",", "[", "]"));
        server.createContext(ACCOUNTS, exchange -> {
            if (requests.incrementAndGet() == 1) {
                entered.countDown();
                waitFor(release);
                json(exchange, firstChunk);
            } else {
                json(exchange, "[" + account(101) + "]");
            }
        });

        var accepted = caller.submit(() -> client.getByIds(ids));
        try {
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            pause();
        } finally {
            release.countDown();
        }

        assertThatThrownBy(() -> accepted.get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(CoreAccountClient.CoreUnavailable.class);
        assertThat(requests.get()).isEqualTo(1);
    }

    // Core の会員照会契約に沿った合成識別情報を返す。
    private static String account(long id) {
        return "{\"id\":%d,\"publicId\":\"ACCOUNT-%d\",\"username\":\"Fixture\"}".formatted(id, id);
    }

    // 個別ジョブを露出しない管理ファイルで、新規受付だけを止める。
    private void pause() throws IOException {
        Files.createFile(directory.resolve("pause"));
    }

    // 同じディレクトリを再指定すると中断した通知の状態を引き継ぐ。
    private CoreCallMaintenance enabled() {
        return new CoreCallMaintenance(directory.toString(), jdbc);
    }

    // 実際のアカウントロック・JDBC・Core HTTP 境界を組み合わせる。
    private AnalysisNotificationRelay relay(CoreCallMaintenance maintenance, DataSourceTransactionManager transactions) {
        return new AnalysisNotificationRelay(jdbc, new AccountBookWriteGuard(jdbc), transactions, core, "fixture",
                maintenance);
    }

    // テスト用の通知は実際の期間列とジョブ ID を持つ。
    private void enqueue(long job) {
        jdbc.update("INSERT INTO account_book_analysis_notification VALUES (?, 41, 71, ?, ?)",
                job, LocalDate.of(2026, 1, 1), LocalDate.of(2026, 2, 1));
    }

    // 残存する合成ジョブを読み、テストの外には出さない。
    private Long pending() {
        return jdbc.queryForList("SELECT job_id FROM account_book_analysis_notification ORDER BY job_id", Long.class)
                .stream().findFirst().orElse(null);
    }

    // 必ず受理を観測してから試験側が停止を発行する。
    private static void waitFor(CountDownLatch release) throws IOException {
        try {
            if (!release.await(4, TimeUnit.SECONDS)) {
                throw new IOException("fixture response was not released");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException(error);
        }
    }

    // Core の認証応答の形式を保つ。
    private static void json(HttpExchange exchange, String json) throws IOException {
        try (exchange) {
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    // 通知のリクエスト本体を読み切ってから、応答を返す。
    private static void finish(HttpExchange exchange, int code) throws IOException {
        try (exchange) {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(code, -1);
        }
    }
}
