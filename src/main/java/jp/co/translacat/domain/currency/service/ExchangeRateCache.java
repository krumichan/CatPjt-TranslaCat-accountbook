package jp.co.translacat.domain.currency.service;

import jp.co.translacat.domain.currency.entity.ExchangeRate;
import jp.co.translacat.domain.currency.repository.ExchangeRateRepository;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.Optional;

/**
 * Cache commits independently: duplicate insert cannot poison an enclosing receipt batch.
 */
@Component
public class ExchangeRateCache {
    private final ExchangeRateRepository repository;
    private final TransactionTemplate transaction;

    public ExchangeRateCache(ExchangeRateRepository repository, PlatformTransactionManager manager) {
        this.repository = repository;
        this.transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /** 通貨ペア、要求日と供給元が一致する確定済みレートを別取引で読み、未保存の場合は空を返す。 */
    public Optional<ExchangeRate> find(String source, String target, LocalDate date, String provider) {
        return transaction.execute(status
                -> repository.findBySourceCurrencyCodeAndTargetCurrencyCodeAndRequestedRateDateAndProvider(
                        source, target, date, provider));
    }

    /** 正規化済み見積もりを別取引で保存する。同じキーがあれば取得時刻を比較し、確定したレートを返す。 */
    public ExchangeRate saveOrRefresh(ExchangeRate rate) {
        try {
            return transaction.execute(status -> {
                // 同じキーをロックしてから取得時刻を比較し、別インスタンスの新しい見積もりで古い値に戻さない。
                var existing = repository.findForUpdate(rate.getSourceCurrencyCode(), rate.getTargetCurrencyCode(),
                        rate.getRequestedRateDate(), rate.getProvider());
                if (existing.isPresent()) {
                    ExchangeRate stored = existing.get();
                    if (stored.getRateFetchedAt() == null
                            || !stored.getRateFetchedAt().isAfter(rate.getRateFetchedAt())) {
                        stored.refresh(rate.getRate(), rate.getRateDate(), rate.getRateFetchedAt());
                    }
                    return repository.saveAndFlush(stored);
                }

                // 照合対象の見積もりが存在しない場合だけ挿入する。同時挿入は取引の外で先に確定した値を読み直す。
                return repository.saveAndFlush(rate);
            });
        // 同時挿入が競合した場合は失敗した取引を抜け、別取引で勝った行を読む。行が無ければ元の例外を返す。
        } catch (DataIntegrityViolationException duplicate) {
            return find(rate.getSourceCurrencyCode(), rate.getTargetCurrencyCode(), rate.getRequestedRateDate(),
                    rate.getProvider())
                    .orElseThrow(() -> duplicate);
        }
    }

    public ExchangeRate saveOrGet(ExchangeRate rate) {
        return saveOrRefresh(rate);
    }
}
