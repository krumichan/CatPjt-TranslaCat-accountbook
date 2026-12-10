package jp.co.translacat.batch.accountbook;

import jp.co.translacat.batch.accountbook.service.AccountBookFixedCostBatchService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.YearMonth;
import java.time.ZoneId;

/** 既存の月次スケジュールで、帳簿ごとの定期支出を作成する。 */
@ConditionalOnProperty(name = "accountbook.write-enabled", havingValue = "true")
@Slf4j
@Component
@RequiredArgsConstructor
public class AccountBookFixedCostBatch {
    private final AccountBookFixedCostBatchService accountBookFixedCostBatchService;

    @Value("${translacat.batch.fixed-cost.enabled:true}") private boolean enabled;

    @Value("${translacat.batch.zone:Asia/Tokyo}") private String zone;

    /** 選択されたタイムゾーンの対象月を生成し、最後に帳簿ごとの集計を記録する。 */
    @Scheduled(cron = "${translacat.batch.fixed-cost.current-month.cron:0 0 3 1 * *}",
            zone = "${translacat.batch.zone:Asia/Tokyo}")
    public void generateCurrentMonthFixedCostTransactions() {
        if (!enabled) {
            log.info("Fixed cost batch is disabled.");
            return;
        }

        // スケジュールと同じタイムゾーンから実行対象月を一度決める。処理中に月をまたいでも対象を切り替えない。
        YearMonth targetMonth = YearMonth.now(ZoneId.of(zone));

        log.info("Fixed cost batch started. targetMonth={}", targetMonth);

        // 対象月を生成処理に渡し、集計は処理が返した帳簿単位の結果から記録する。
        AccountBookFixedCostBatchResult result =
                accountBookFixedCostBatchService.generateTransactionsForMonth(targetMonth);

        log.info(
                "Fixed cost batch finished. targetMonth={}, targetAccountBookCount={}, successAccountBookCount={}, failedAccountBookCount={}, generatedTransactionCount={}",
                result.targetMonth(), result.targetAccountBookCount(), result.successAccountBookCount(),
                result.failedAccountBookCount(), result.generatedTransactionCount());
    }
}
