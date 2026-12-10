package jp.co.translacat.domain.accountbook.analysis.service;

import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.analysis.dto.SpendingAnalysisDtos.Request;
import jp.co.translacat.domain.accountbook.analysis.dto.SpendingAnalysisDtos.Response;
import jp.co.translacat.domain.accountbook.analysis.repository.SpendingAnalysisJobStore;
import jp.co.translacat.domain.accountbook.analysis.repository.SpendingAnalysisJobStore.Job;
import jp.co.translacat.domain.accountbook.analysis.repository.SpendingAnalysisJobStore.Status;
import jp.co.translacat.domain.accountbook.lifecycle.AccountBookWriteGuard;
import jp.co.translacat.domain.accountbook.member.enums.AccountBookMemberRole;
import jp.co.translacat.domain.accountbook.member.repository.AccountBookMemberRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.concurrent.CancellationException;

/** 가계부 분석 작업을 등록하고 실행권·취소·이력 쓰기를 저장소와 조율한다. */
@Service
@Slf4j
public class SpendingAnalysisJobService {
    private static final Duration LEASE = Duration.ofMinutes(10);
    // AiServerClient의 250초 HTTP 제한에 결과 전송 여유를 더한다.
    private static final Duration PROVIDER_BUDGET = Duration.ofSeconds(270);
    private static final String FAILED = "SPENDING_ANALYSIS_FAILED";

    private final SpendingAnalysisJobStore store;
    private final AccountBookAccessService access;
    private final AccountBookMemberRepository members;
    private final SpendingAnalysisService analysis;
    private final SpendingAnalysisHistoryService history;
    private final SpendingAnalysisNotifications notifications;
    private final TransactionTemplate tx;

    /** 접근 확인과 DB 변경을 같은 경계에서 수행할 수 있도록 분석 서비스와 트랜잭션을 연결한다. */
    public SpendingAnalysisJobService(SpendingAnalysisJobStore store, AccountBookAccessService access,
            AccountBookMemberRepository members, SpendingAnalysisService analysis,
            SpendingAnalysisHistoryService history, SpendingAnalysisNotifications notifications,
            PlatformTransactionManager transactions) {
        this.store = store;
        this.access = access;
        this.members = members;
        this.analysis = analysis;
        this.history = history;
        this.notifications = notifications;
        this.tx = new TransactionTemplate(transactions);
    }

    public record View(long id, LocalDate periodStart, LocalDate periodEndExclusive, Status status, boolean canCancel,
            boolean requestedByMe, String analysisId, String errorCode) {}

    /** 사용자가 열 수 있는 가계부에 대기 작업을 등록하고 현재 화면을 반환한다. 이미 같은 장부에 실행 작업이 있으면 충돌로 응답한다. */
    public View enqueue(long bookId, long userId, Request request) {
        return view(submit(bookId, userId, request, null), userId);
    }

    /** 구형 동기 요청에서 장부당 작업 슬롯을 얻은 뒤 분석 결과를 반환한다. 실행 중 취소되거나 이미 실행 중이면 충돌 오류를 낸다. */
    public Response runLegacy(long bookId, long userId, Request request) {
        // 기존 모바일 POST 응답 형식과 지문 검사를 보존하며 같은 DB 슬롯을 사용한다.
        var job = submit(bookId, userId, request, Instant.now().plus(LEASE));
        return execute(job, true);
    }

    // 기간을 계산하고 접근이 허용되는 시점에 작업을 등록한다. 실행권 시각이 없으면 대기로 등록한다.
    private Job submit(long bookId, long userId, Request request, Instant leaseUntil) {
        var range = SpendingAnalysisPeriods.resolve(request);
        try {
            // 접근 검사와 등록을 한 트랜잭션에 묶어 장부 삭제와 새 작업 등록이 교차하지 않게 한다.
            return Objects.requireNonNull(tx.execute(transaction -> {
                access.getAccessibleAccountBook(bookId, userId);
                return store.insert(bookId, userId, request, range, leaseUntil);
            }));
        } catch (DuplicateKeyException error) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "ANALYSIS_IN_PROGRESS");
        }
    }

    /** 장부 진행 중 작업을 우선 반환하고, 없으면 요청자 자신의 최근 작업을 반환한다. 둘 다 없을 때는 null이다. */
    public View current(long bookId, long userId) {
        access.getAccessibleAccountBook(bookId, userId);
        return store.active(bookId)
                .or(() -> store.latestRequested(bookId, userId))
                .map(job -> view(job, userId))
                .orElse(null);
    }

    /** 열람 가능한 장부의 특정 분석 작업을 반환한다. 해당 장부에 작업 번호가 없으면 미발견 오류를 낸다. */
    public View get(long bookId, long userId, long jobId) {
        access.getAccessibleAccountBook(bookId, userId);
        return view(find(bookId, jobId), userId);
    }

    /** 현재 장부 소유자가 작업의 취소를 요청하고 최종 상태를 받는다. 소유권이 없는 사용자에게는 금지 오류를 반환한다. */
    public View cancel(long bookId, long userId, long jobId) {
        return tx.execute(transaction -> {
            // 요청자 본인이라도 현재 가계부 소유자가 아니면 취소할 수 없다.
            access.getAccessibleAccountBook(bookId, userId);
            if (!isOwner(bookId, userId)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "ANALYSIS_CANCEL_FORBIDDEN");
            }

            // 수정 전에 행을 잠가 완료와 취소의 순서를 정한다. 변경 후 같은 잠금 범위에서 화면 상태를 다시 읽는다.
            var job = lock(bookId, jobId);
            store.cancel(job.id());
            return view(lock(bookId, jobId), userId);
        });
    }

    // 장부 범위로 작업을 읽는다. 다른 장부에 있는 번호도 같은 미발견 오류를 낸다.
    private Job find(long bookId, long jobId) {
        return store.find(bookId, jobId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ANALYSIS_JOB_NOT_FOUND"));
    }

    // 호출자가 연 쓰기 트랜잭션에서 작업 행을 잠근다. 그 장부에 작업이 없으면 미발견 오류를 낸다.
    private Job lock(long bookId, long jobId) {
        return store.lock(bookId, jobId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ANALYSIS_JOB_NOT_FOUND"));
    }

    private boolean isOwner(long bookId, long userId) {
        return members.existsByAccountBook_IdAndUserIdAndRoleAndDeletedFalse(
                bookId, userId, AccountBookMemberRole.OWNER);
    }

    // 현재 상태와 소유권으로 취소 버튼을 결정하고, 내부 실패 코드는 원래 요청자에게만 전달한다.
    private View view(Job job, long userId) {
        boolean canCancel =
                (job.status() == Status.QUEUED || job.status() == Status.RUNNING)
                        && isOwner(job.bookId(), userId);
        return new View(job.id(), job.start(), job.endExclusive(), job.status(), canCancel, job.requestedBy() == userId,
                job.analysisId(), job.requestedBy() == userId ? job.errorCode() : null);
    }

    // 현재 시각을 기준으로 실행권 기한이 지난 작업을 정리한다.
    void expire() {
        store.expire(Instant.now());
    }

    // 다음 대기 작업을 하나 찾고 실제 실행권을 획득한 경우에만 외부 분석을 실행한다.
    void runNext() {
        var job = store.nextQueued().orElse(null);
        if (job == null) {
            return;
        }

        // 削除フェンスと帳簿の所属を確かめてから、ジョブを RUNNING として外部呼び出しを許可する。
        boolean claimed;
        try {
            claimed = Boolean.TRUE.equals(tx.execute(ignored -> {
                access.getAccessibleAccountBook(job.bookId(), job.requestedBy());
                return store.claim(job.id(), Instant.now().plus(LEASE));
            }));
        } catch (AccountBookWriteGuard.Rejected | IllegalArgumentException noLongerAllowed) {
            store.cancel(job.id());
            return;
        }

        // 실행권을 먼저 커밋하고 긴 외부 요청은 트랜잭션 밖에서 진행한다.
        if (claimed) {
            execute(job, false);
        }
    }

    // 실행권이 있는 작업으로 분석하고, 같은 작업이 완료를 승인받은 경우에만 이력과 알림을 기록한다.
    private Response execute(Job job, boolean legacy) {
        try {
            var request = store.request(job.id());
            if (request == null)
                throw new CancellationException();

            // 공급자 호출은 트랜잭션 밖에서 진행하고, 취소·만료를 확인한 뒤에만 시작한다.
            var result = analysis.generate(job.bookId(), job.requestedBy(), request, legacy,
                    () -> store.canCallProvider(job.id(), Instant.now().plus(PROVIDER_BUDGET)));

            // 호출이 끝난 뒤 장부 접근과 완료 조건을 다시 검사한다. 호출 중에 발생한 삭제나 취소가 이력보다 앞서야 한다.
            boolean committed = Boolean.TRUE.equals(tx.execute(transaction -> {
                access.getAccessibleAccountBook(job.bookId(), job.requestedBy());
                if (!store.complete(job.id(), result.analysisId(), Instant.now()))
                    return false;

                // 이력, 완료 상태, 수신자 한 명의 알림을 한 번에 커밋한다.
                history.save(job.bookId(), job.requestedBy(), result);
                notifications.notifySpendingAnalysisCompleted(
                        job.requestedBy(), job.bookId(), job.id(), job.start(), job.endExclusive());
                return true;
            }));
            if (!committed)
                throw new CancellationException();
            return result;
        } catch (RuntimeException error) {
            String code = errorCode(error);
            store.finishWithoutResult(job.id(), code);
            if (!(error instanceof CancellationException)) {
                // 오류 진단에 요청 본문, 거래 데이터, 사용자나 가계부 번호를 남기지 않는다.
                log.warn("Spending analysis job failed: code={}, exceptionType={}", code,
                        error.getClass().getSimpleName());
            }
            // 동기 호출은 오류를 그대로 전달한다. 워커는 실패 상태를 저장했으므로 다음 작업을 처리한다.
            if (legacy) {
                if (error instanceof CancellationException) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "ANALYSIS_CANCELED");
                }
                throw error;
            }
            return null;
        }
    }

    // 공개 작업 화면에서 처리할 수 있는 허용 오류만 보존하고, 나머지는 공통 실패 코드로 바꾼다.
    private static String errorCode(RuntimeException error) {
        if (error instanceof ResponseStatusException status && status.getReason() != null) {
            return switch (status.getReason()) {
                case "SPENDING_ANALYSIS_UNAVAILABLE", "STALE_SNAPSHOT", "SPENDING_ANALYSIS_TOO_LARGE" ->
                    status.getReason();
                default -> FAILED;
            };
        }
        return FAILED;
    }
}
