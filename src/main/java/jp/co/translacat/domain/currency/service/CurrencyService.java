package jp.co.translacat.domain.currency.service;

import jp.co.translacat.domain.accountbook.accountbook.repository.AccountBookRepository;
import jp.co.translacat.domain.currency.dto.*;
import jp.co.translacat.domain.currency.entity.Currency;
import jp.co.translacat.domain.currency.repository.CurrencyRepository;
import jp.co.translacat.domain.accountbook.lifecycle.AccountBookWriteGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class CurrencyService {
    private final AccountBookWriteGuard writeGuard;
    private final CurrencyRepository currencyRepository;
    private final AccountBookRepository accountBookRepository;

    /**
     * 通貨コードを正規化して、有効な通貨だけを返す。
     * @param currencyCode 照会するコード。前後の空白は除去する。
     * @return 現在有効な通貨エンティティ。
     * @throws IllegalArgumentException コードが未指定、未登録、または無効の場合。
     */
    public Currency getEnabledCurrencyByCode(String currencyCode) {
        String normalizedCode = normalizeCode(currencyCode);

        return currencyRepository.findByCodeAndEnabledTrue(normalizedCode)
                .orElseThrow(() -> new IllegalArgumentException("사용할 수 없는 통화입니다."));
    }

    /** 有効な通貨をコードの昇順で選択肢用の DTO として返す。 */
    public List<CurrencyResponseDto> listEnabledCurrencies() {
        return currencyRepository.findAllByEnabledTrueOrderByCodeAsc().stream().map(CurrencyResponseDto::from).toList();
    }

    /** 無効な通貨も含め、管理画面用 DTO をコードの昇順で返す。 */
    public List<AdminCurrencyResponseDto> listAdminCurrencies() {
        return currencyRepository.findAllByOrderByCodeAsc().stream().map(AdminCurrencyResponseDto::from).toList();
    }

    /**
     * 通貨を登録し、保存した管理用 DTO を返す。基準通貨にする場合は同じトランザクションで既存の指定を解除する。
     * @param dto 登録するコード・表示項目・桁数・基準指定。
     * @throws IllegalArgumentException コードが空、または正規化後に重複する場合。
     */
    @Transactional
    public AdminCurrencyResponseDto create(CurrencyCreateRequestDto dto) {
        // 現在のアカウントの書き込み可否を最初に確認し、正規化後のコードで重複を判定する。
        writeGuard.checkCurrentAccount();
        String normalizedCode = normalizeCode(dto.code());

        if (currencyRepository.existsByCode(normalizedCode)) {
            throw new IllegalArgumentException("이미 등록된 통화 코드입니다.");
        }

        // 新しい通貨の保存前に既存の基準指定を解除する。変更は同じトランザクションに含める。
        if (Boolean.TRUE.equals(dto.baseCurrency())) {
            unsetAllBaseCurrencies();
        }

        Currency currency =
                Currency.create(
                        normalizedCode,
                        dto.name().trim(),
                        dto.symbol() == null ? null : dto.symbol().trim(),
                        dto.decimalPlaces(),
                        Boolean.TRUE.equals(dto.baseCurrency()));

        return AdminCurrencyResponseDto.from(currencyRepository.save(currency));
    }

    /**
     * 指定 ID の通貨の名称・記号・小数桁数を更新し、管理用 DTO を返す。
     * @throws IllegalArgumentException ID に対応する通貨が見つからない場合。
     */
    @Transactional
    public AdminCurrencyResponseDto update(Long currencyId, CurrencyUpdateRequestDto dto) {
        writeGuard.checkCurrentAccount();
        Currency currency = currencyRepository.findById(currencyId)
                                    .orElseThrow(() -> new IllegalArgumentException("통화를 찾을 수 없습니다."));

        // 対象を確定してから表示値を整形し、管理されたエンティティに反映する。
        currency.update(dto.name().trim(), dto.symbol() == null ? null : dto.symbol().trim(), dto.decimalPlaces());

        return AdminCurrencyResponseDto.from(currency);
    }

    /**
     * 未参照の通貨を削除して true を返す。
     * @throws IllegalArgumentException 通貨が存在しない、基準通貨である、または家計簿が参照している場合。
     */
    @Transactional
    public Boolean delete(Long currencyId) {
        writeGuard.checkCurrentAccount();
        Currency currency = currencyRepository.findById(currencyId)
                                    .orElseThrow(() -> new IllegalArgumentException("통화를 찾을 수 없습니다."));

        // 削除前に基準通貨と家計簿からの参照を確認し、どちらかが残る対象は保持する。
        if (currency.isBaseCurrency()) {
            throw new IllegalArgumentException("기본 통화는 삭제할 수 없습니다.");
        }

        if (accountBookRepository.existsByCurrency_Id(currencyId)) {
            throw new IllegalArgumentException("사용 중인 통화는 삭제할 수 없습니다. 비활성화로 전환해주세요.");
        }

        currencyRepository.delete(currency);

        return true;
    }

    /** 呼び出し側の書き込みトランザクションで、現在の基準通貨の指定を解除する。 */
    private void unsetAllBaseCurrencies() {
        currencyRepository.findAllByBaseCurrencyTrue().forEach(Currency::unsetBaseCurrency);
    }

    /** コードが空なら例外にし、照会と保存に共通の大文字表記に整える。 */
    private String normalizeCode(String currencyCode) {
        if (currencyCode == null || currencyCode.isBlank()) {
            throw new IllegalArgumentException("통화 코드는 필수입니다.");
        }

        return currencyCode.trim().toUpperCase();
    }

    /**
     * 通貨の有効状態を設定して更新後の管理用 DTO を返す。フラグが true のときにだけ有効にする。
     * @throws IllegalArgumentException ID に対応する通貨が見つからない場合。
     */
    @Transactional
    public AdminCurrencyResponseDto updateEnabled(Long currencyId, CurrencyEnabledUpdateRequestDto dto) {
        writeGuard.checkCurrentAccount();
        Currency currency = currencyRepository.findById(currencyId)
                                    .orElseThrow(() -> new IllegalArgumentException("통화를 찾을 수 없습니다."));

        // 状態の対象を確定した後、管理されたエンティティに有効フラグを反映する。
        currency.changeEnabled(Boolean.TRUE.equals(dto.enabled()));

        return AdminCurrencyResponseDto.from(currency);
    }

    /**
     * 有効な通貨を基準に切り替え、対象の管理用 DTO を返す。旧指定の解除も同一トランザクションで行う。
     * @throws IllegalArgumentException ID に対応する通貨がない、または無効の場合。
     */
    @Transactional
    public AdminCurrencyResponseDto setBaseCurrency(Long currencyId) {
        writeGuard.checkCurrentAccount();
        Currency targetCurrency = currencyRepository.findById(currencyId)
                                          .orElseThrow(() -> new IllegalArgumentException("통화를 찾을 수 없습니다."));

        if (!targetCurrency.isEnabled()) {
            throw new IllegalArgumentException("비활성화된 통화는 기본 통화로 설정할 수 없습니다.");
        }

        // 候補の有効性を確認した後にだけ、従来の指定を解除して対象へ切り替える。
        currencyRepository.findAllByBaseCurrencyTrue().forEach(Currency::unsetBaseCurrency);

        targetCurrency.setBaseCurrency();

        return AdminCurrencyResponseDto.from(targetCurrency);
    }
}
