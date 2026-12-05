package jp.co.translacat.global.exception;

/** ガケイボが利用する既存の AI 通信エラーのレスポンス契約を保持する。 */
public class AiServerCommunicationException extends RuntimeException {
    /** 外部のレスポンスや認証情報を公開エラーメッセージに含めず、原因を内部に保持する。 */
    public AiServerCommunicationException(String message, Throwable cause) {
        super(message, cause);
    }

    /** レシート分析の既存レスポンスでは汎用エラーコードを空欄にする。 */
    public String getErrorCode() {
        return "";
    }
}
