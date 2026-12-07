package jp.co.translacat.domain.accountbook.receiptkeyword.service;

import jp.co.translacat.domain.accountbook.receiptkeyword.dto.*;
import jp.co.translacat.domain.accountbook.receiptkeyword.entity.ReceiptKeyword;
import jp.co.translacat.domain.accountbook.receiptkeyword.entity.ReceiptOcrSetting;
import jp.co.translacat.domain.accountbook.receiptkeyword.enums.ReceiptKeywordType;
import jp.co.translacat.domain.accountbook.receiptkeyword.repository.ReceiptKeywordRepository;
import jp.co.translacat.domain.accountbook.receiptkeyword.repository.ReceiptOcrSettingRepository;
import jp.co.translacat.domain.currency.repository.CurrencyRepository;
import jp.co.translacat.domain.accountbook.lifecycle.AccountBookWriteGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AdminReceiptAiSettingService {
    private final AccountBookWriteGuard writeGuard;
    private final ReceiptOcrSettingRepository receiptOcrSettingRepository;
    private final ReceiptKeywordRepository receiptKeywordRepository;
    private final CurrencyRepository currencyRepository;

    /**
     * 削除されていない OCR 設定を通貨コード順で返す。
     */
    public List<AdminReceiptOcrSettingResponseDto> getOcrSettings() {
        return receiptOcrSettingRepository.findAllByDeletedFalseOrderByCurrencyCodeAsc()
                .stream()
                .map(AdminReceiptOcrSettingResponseDto::from)
                .toList();
    }

    /**
     * 現在のアカウントを検査してから有効な OCR 設定の言語と有効状態を更新する。設定が見つからなければ失敗する。
     */
    @Transactional
    public AdminReceiptOcrSettingResponseDto updateOcrSetting(
            Long settingId, AdminReceiptOcrSettingUpdateRequestDto request) {
        writeGuard.checkCurrentAccount();
        ReceiptOcrSetting setting = receiptOcrSettingRepository.findByIdAndDeletedFalse(settingId).orElseThrow(
                () -> new IllegalArgumentException("OCR 설정을 찾을 수 없습니다."));

        // 欠落した設定を拒否した後、受け付ける言語の表記を揃えて設定を更新する。
        setting.update(normalizeOcrLanguage(request.ocrLanguage()), request.enabled());

        return AdminReceiptOcrSettingResponseDto.from(setting);
    }

    /**
     * 削除されていないキーワードを言語、通貨、種類、表示順、ID の順で返す。
     */
    public List<AdminReceiptKeywordResponseDto> getKeywords() {
        return receiptKeywordRepository
                .findAllByDeletedFalseOrderByOcrLanguageAscCurrencyCodeAscKeywordTypeAscDisplayOrderAscIdAsc()
                .stream()
                .map(AdminReceiptKeywordResponseDto::from)
                .toList();
    }

    /**
     * 現行アカウントで正規化した OCR キーワードを登録し、登録済みのビューを返す。未登録通貨や重複は拒否する。
     */
    @Transactional
    public AdminReceiptKeywordResponseDto createKeyword(AdminReceiptKeywordCreateRequestDto request) {
        writeGuard.checkCurrentAccount();
        String currencyCode = normalizeCurrencyCodeOrNull(request.currencyCode());
        String ocrLanguage = normalizeOcrLanguage(request.ocrLanguage());
        ReceiptKeywordType keywordType = request.keywordType();
        String keyword = normalizeKeyword(request.keyword());

        // 入力表記を揃えた後で、指定通貨の存在と同じ条件の重複を検証する。
        validateCurrencyCodeIfPresent(currencyCode);
        validateDuplicateKeyword(null, currencyCode, ocrLanguage, keywordType, keyword);

        ReceiptKeyword savedKeyword =
                receiptKeywordRepository.save(ReceiptKeyword.create(currencyCode, ocrLanguage, keywordType, keyword,
                        request.enabled() == null || Boolean.TRUE.equals(request.enabled()), request.displayOrder()));

        return AdminReceiptKeywordResponseDto.from(savedKeyword);
    }

    /**
     * 有効なキーワードを指定条件で更新する。対象自身は重複とせず、別の有効行と衝突すれば失敗する。
     */
    @Transactional
    public AdminReceiptKeywordResponseDto updateKeyword(Long keywordId, AdminReceiptKeywordUpdateRequestDto request) {
        writeGuard.checkCurrentAccount();
        ReceiptKeyword targetKeyword = receiptKeywordRepository.findByIdAndDeletedFalse(keywordId).orElseThrow(
                () -> new IllegalArgumentException("키워드를 찾을 수 없습니다."));

        // 対象行を確定してから、新しい条件を登録時と同じ形に正規化して照合する。
        String currencyCode = normalizeCurrencyCodeOrNull(request.currencyCode());
        String ocrLanguage = normalizeOcrLanguage(request.ocrLanguage());
        ReceiptKeywordType keywordType = request.keywordType();
        String keyword = normalizeKeyword(request.keyword());

        validateCurrencyCodeIfPresent(currencyCode);
        validateDuplicateKeyword(keywordId, currencyCode, ocrLanguage, keywordType, keyword);

        targetKeyword.update(
                currencyCode, ocrLanguage, keywordType, keyword, request.enabled(), request.displayOrder());

        return AdminReceiptKeywordResponseDto.from(targetKeyword);
    }

    /**
     * 現在のアカウントを検査し、指定した有効なキーワードを論理削除する。見つからなければ失敗する。
     */
    @Transactional
    public Boolean deleteKeyword(Long keywordId) {
        writeGuard.checkCurrentAccount();
        ReceiptKeyword keyword = receiptKeywordRepository.findByIdAndDeletedFalse(keywordId).orElseThrow(
                () -> new IllegalArgumentException("키워드를 찾을 수 없습니다."));

        keyword.delete();

        return true;
    }

    // 同じ通貨・言語・種類・語句の有効行が別 ID で見つかったときだけ重複とする。新規作成は現在 ID を渡さない。
    private void validateDuplicateKeyword(Long currentKeywordId, String currencyCode, String ocrLanguage,
            ReceiptKeywordType keywordType, String keyword) {
        receiptKeywordRepository
                .findFirstByCurrencyCodeAndOcrLanguageAndKeywordTypeAndKeywordAndDeletedFalse(
                        currencyCode, ocrLanguage, keywordType, keyword)
                .filter(existingKeyword -> !existingKeyword.getId().equals(currentKeywordId))
                .ifPresent(existingKeyword -> { throw new IllegalArgumentException("이미 등록된 키워드입니다."); });
    }

    // 指定のある通貨コードだけを登録済み通貨と照合する。空指定は共通キーワードに使う。
    private void validateCurrencyCodeIfPresent(String currencyCode) {
        if (currencyCode == null) {
            return;
        }

        if (!currencyRepository.existsByCode(currencyCode)) {
            throw new IllegalArgumentException("등록되지 않은 통화 코드입니다.");
        }
    }

    // 空の入力を共通設定の null にし、それ以外は外側の空白を除いて大文字に揃える。
    private String normalizeCurrencyCodeOrNull(String currencyCode) {
        if (currencyCode == null || currencyCode.isBlank()) {
            return null;
        }

        return currencyCode.trim().toUpperCase();
    }

    // 必須の OCR 言語を空白除去と小文字化で統一する。欠落や空欄は拒否する。
    private String normalizeOcrLanguage(String ocrLanguage) {
        if (ocrLanguage == null || ocrLanguage.isBlank()) {
            throw new IllegalArgumentException("OCR 언어는 필수입니다.");
        }

        return ocrLanguage.trim().toLowerCase();
    }

    // 表示と重複照合に渡す語句の外側の空白を除く。未入力は拒否する。
    private String normalizeKeyword(String keyword) {
        if (keyword == null || keyword.isBlank()) {
            throw new IllegalArgumentException("키워드는 필수입니다.");
        }

        return keyword.trim();
    }
}