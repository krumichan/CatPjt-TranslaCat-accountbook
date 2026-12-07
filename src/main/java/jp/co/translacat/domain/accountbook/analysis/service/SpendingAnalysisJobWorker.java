package jp.co.translacat.domain.accountbook.analysis.service;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@ConditionalOnProperty(name = "accountbook.write-enabled", havingValue = "true")
@Component
@RequiredArgsConstructor
public class SpendingAnalysisJobWorker {
    private static final int WORKERS = 2;

    private final SpendingAnalysisJobService jobs;
    private final ExecutorService executor =
            new ThreadPoolExecutor(WORKERS, WORKERS, 0, TimeUnit.SECONDS, new SynchronousQueue<>());

    /** 만료된 작업을 먼저 닫고 비어 있는 실행 스레드에 DB 대기열 처리를 맡긴다. */
    @Scheduled(fixedDelayString = "${account-book.spending-analysis.poll-delay-ms:2000}")
    public void poll() {
        // 만료된 리스를 먼저 종료해 지나간 호출을 복구 대상으로 남기지 않는다.
        jobs.expire();

        // 실행할 슬롯이 있는 경우에만 처리를 맡긴다. 전부 사용 중이면 작업은 DB에서 다음 스캔을 기다린다.
        for (int index = 0; index < WORKERS; index++) {
            try {
                executor.execute(jobs::runNext);
            } catch (RejectedExecutionException busy) {
                break;
            }
        }
    }

    // 새 처리를 중지하고 실행 중인 스레드에 중단을 요청한다. 기존 DB 리스는 저장 경계에서 정리한다.
    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
