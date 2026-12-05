package jp.co.translacat.domain.accountbook.accountbook.exception;

/** 存在しない帳簿と、呼び出し元に開示できない帳簿を同じ契約で扱う。 */
public final class AccountBookNotFoundException extends IllegalArgumentException {
    /** 帳簿名・ID・会員情報を含まない公開メッセージを設定する。 */
    public AccountBookNotFoundException() {
        super("가계부를 찾을 수 없습니다.");
    }
}
