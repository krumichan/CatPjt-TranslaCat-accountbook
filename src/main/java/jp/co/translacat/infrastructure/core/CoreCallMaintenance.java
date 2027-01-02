package jp.co.translacat.infrastructure.core;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 管理用のローカルファイルで Core の新規呼び出しと通知開始を一緒に止める。 */
@Component
final class CoreCallMaintenance {
    private static final Logger LOG = LoggerFactory.getLogger(CoreCallMaintenance.class);
    private final Path directory;
    private final JdbcTemplate jdbc;
    private final UUID process = UUID.randomUUID();
    private int coreInFlight;
    private boolean notificationInFlight;
    private boolean notificationRecordUncertain;

    /**
     * 空の設定では従来の処理を有効にし、管理ファイルを作らない。
     * @param directoryName 単一の通知プロセスが使う、再起動しても残る管理ディレクトリ。
     * @param jdbc 保留行の件数を管理用の状態へ出すためのガケイボ DB 接続。
     */
    CoreCallMaintenance(@Value("${accountbook.core.maintenance-directory:}") String directoryName,
            JdbcTemplate jdbc) {
        directory = directoryName.isBlank() ? null : Path.of(directoryName);
        if (directory != null && (!directory.isAbsolute()
                || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))) {
            throw new IllegalArgumentException("Core maintenance directory must be an existing absolute directory");
        }
        this.jdbc = jdbc;
    }

    /**
     * 応答の検証まで一件を計上する。停止中の依存障害は従来どおり CoreUnavailable として扱う。
     * @return try-with-resources で確実に閉じる受付枠。
     */
    synchronized CoreCall admitCore() {
        if (directory == null) {
            return () -> { };
        }
        if (isPaused()) {
            throw new CoreAccountClient.CoreUnavailable();
        }
        coreInFlight++;
        return this::finishCore;
    }

    // 応答が成功・失敗のどちらで終わっても受付枠を戻す。
    private synchronized void finishCore() {
        coreInFlight--;
    }

    /** ポーリングと各行の受付で停止状態を再確認する。 */
    synchronized boolean canPoll() {
        return directory == null || (!isPaused() && !notificationInFlight
                && !notificationRecordUncertain && !hasUnresolvedNotification());
    }

    /**
     * 一件を受け付ける。受付後に停止された場合は、処理中の DB トランザクションに結果を残させる。
     * @return 停止中・未確定・別の通知処理中なら null。
     */
    synchronized NotificationCall admitNotification() {
        if (!canPoll()) {
            return null;
        }
        if (directory != null) {
            notificationInFlight = true;
        }
        return new NotificationCall();
    }

    /** 停止を観測した状態と件数だけを管理ディレクトリへ原子的に書く。 */
    @Scheduled(fixedDelayString = "1000")
    public void publishStatus() {
        if (directory == null) {
            return;
        }
        String status = status();
        Path temporary = null;
        try {
            temporary = Files.createTempFile(directory, "status-", ".tmp");
            Files.writeString(temporary, status);
            Files.move(temporary, directory.resolve("status"), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | SecurityException error) {
            LOG.warn("Accountbook Core maintenance status could not be written");
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException | SecurityException error) {
                    LOG.warn("Accountbook Core maintenance status temporary file could not be removed");
                }
            }
        }
    }

    // 一件ずつの状態は出さない。停止して処理が終わった時点だけ、待機表を件数で照合する。
    private String status() {
        Snapshot before = snapshot();
        String pending = "UNKNOWN";
        if (before.mode().equals("PAUSED") && before.coreCalls() == 0 && !before.notification()) {
            try {
                Long count = jdbc.queryForObject("SELECT COUNT(*) FROM account_book_analysis_notification", Long.class);
                if (count != null && before.equals(snapshot())) {
                    pending = count.toString();
                }
            } catch (DataAccessException error) {
                // DB を確認できなければ停止時の照合は未完了を表す。
            }
        }
        Snapshot current = snapshot();
        if (!current.equals(before)) {
            pending = "UNKNOWN";
        }
        return "process=" + process + "\nobservedAt=" + Instant.now() + "\nmode=" + current.mode()
                + "\ncoreInFlight=" + current.coreCalls() + "\nnotificationInFlight=" + (current.notification() ? 1 : 0)
                + "\nnotificationFence=" + current.fence() + "\noutboxPending=" + pending + "\n";
    }

    // 状態を読めない場合は UNKNOWN にし、Core が新規呼び出しを受け付けない論理と揃える。
    private synchronized Snapshot snapshot() {
        try {
            String mode = exists("pause") ? "PAUSED" : "OPEN";
            String fence = exists("notification-unresolved") ? "PRESENT" : "ABSENT";
            return new Snapshot(mode, coreInFlight, notificationInFlight,
                    notificationRecordUncertain ? "UNKNOWN" : fence);
        } catch (IOException | SecurityException error) {
            return new Snapshot("UNKNOWN", coreInFlight, notificationInFlight, "UNKNOWN");
        }
    }

    // PAUSE の確認が失敗した場合も呼び出しは受け付けない。
    private boolean isPaused() {
        try {
            return exists("pause");
        } catch (IOException | SecurityException error) {
            return true;
        }
    }

    // 発信の成否を確認できない間は通知受付を止める。
    private boolean hasUnresolvedNotification() {
        try {
            return exists("notification-unresolved");
        } catch (IOException | SecurityException error) {
            return true;
        }
    }

    // 親ディレクトリの欠落と、正常な制御ファイルの不在を区別する。
    private boolean exists(String name) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Maintenance directory is unavailable");
        }
        try {
            Files.readAttributes(directory.resolve(name), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return true;
        } catch (NoSuchFileException missing) {
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                throw missing;
            }
            return false;
        }
    }

    // ファイル操作の失敗後は、管理者が調べるまで同じプロセスで再送を受け付けない。
    private synchronized void recordUncertain() {
        notificationRecordUncertain = true;
    }

    // OS 再起動でも残るよう、マーカーの作成・削除はディレクトリまで同期する。
    private void syncDirectory() throws IOException {
        try (var channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    /** Core の応答を処理し終えたときに閉じる受付枠。 */
    interface CoreCall extends AutoCloseable {
        @Override
        void close();
    }

    /** 一件の通知受付と、その送信から DB コミットまでの不確定区間を表す。 */
    final class NotificationCall implements AutoCloseable {
        private boolean marked;

        /** Core へ送る直前に、行の情報を含まないマーカーを永続化する。 */
        void beforeSend() {
            if (directory == null) {
                return;
            }
            try (var marker = FileChannel.open(directory.resolve("notification-unresolved"),
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                marker.force(true);
                syncDirectory();
                marked = true;
            } catch (IOException | SecurityException error) {
                recordUncertain();
                throw new IllegalStateException("Accountbook Core notification fence could not be recorded");
            }
        }

        /** Core の成功応答を得た処理が DB でコミットされた後だけ、不確定区間を解除する。 */
        void committed() {
            if (!marked) {
                return;
            }
            try {
                Files.delete(directory.resolve("notification-unresolved"));
                syncDirectory();
            } catch (IOException | SecurityException error) {
                recordUncertain();
                // 削除の確定に失敗してファイルが見えない場合は、保留を再起動後にも引き継ぐ。
                try {
                    if (!hasUnresolvedNotification()) {
                        beforeSend();
                    }
                } catch (IllegalStateException fenceError) {
                    LOG.error("Accountbook Core notification fence requires reconciliation");
                }
                throw new IllegalStateException("Accountbook Core notification fence could not be cleared");
            }
        }

        /** 取引が失敗しても受付枠だけを戻し、永続フェンスは残す。 */
        @Override
        public void close() {
            synchronized (CoreCallMaintenance.this) {
                if (directory != null) {
                    notificationInFlight = false;
                }
            }
        }
    }

    private record Snapshot(String mode, int coreCalls, boolean notification, String fence) {
    }
}
