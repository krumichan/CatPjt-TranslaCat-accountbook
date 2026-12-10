package jp.co.translacat.global.exception;

import jakarta.persistence.EntityNotFoundException;
import jp.co.translacat.domain.accountbook.accountbook.exception.AccountBookNotFoundException;
import jp.co.translacat.domain.accountbook.transaction.receipt.exception.ReceiptRegistrationException;
import jp.co.translacat.global.dto.ErrorDto;
import jp.co.translacat.global.dto.ResponseDto;
import jp.co.translacat.global.utils.ExceptionUtil;
import jp.co.translacat.global.utils.ResponseUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import java.time.LocalDateTime;
import java.util.Objects;

/** 家計簿の業務・認可・処理例外を共通のエラー DTO と HTTP ステータスへ対応付ける。 */
@Slf4j
@RestControllerAdvice
public class ApiExceptionAdvice {
    /** 削除との同時処理を、公開 API のエラー形式で拒否する。 */
    @ExceptionHandler(jp.co.translacat.domain.accountbook.lifecycle.AccountBookWriteGuard.Rejected.class)
    protected ResponseEntity<ResponseDto<ErrorDto>> handleDeletionFence(Exception error) {
        return this.entity(HttpStatus.CONFLICT, error.getMessage(), "계정 또는 가계부 정리가 진행 중입니다.", error);
    }

    /** アカウント参照の依存障害を既存のエラー形式で返す。 */
    @ExceptionHandler(jp.co.translacat.infrastructure.core.CoreAccountClient.CoreUnavailable.class)
    protected ResponseEntity<ResponseDto<ErrorDto>> handleCoreUnavailable(Exception error) {
        return this.entity(HttpStatus.SERVICE_UNAVAILABLE, "ACCOUNT_SERVICE_UNAVAILABLE",
                "계정 서비스를 사용할 수 없습니다.", error);
    }

    /** レシート登録を拒否した理由と例外が持つ HTTP ステータス・エラーコードをそのまま応答に使う。 */
    @ExceptionHandler(ReceiptRegistrationException.class)
    protected ResponseEntity<ResponseDto<ErrorDto>> handleReceiptRegistrationException(ReceiptRegistrationException e) {
        String responseMessage = this.trace(e);
        log.warn("Receipt registration rejected: code={}, message={}", e.getErrorCode(), e.getMessage());
        return this.entity(e.getStatus(), e.getErrorCode(), responseMessage, e);
    }

    /** ファイルが受け付け上限を超えた場合に HTTP 413 と固定コードを返す。サーバーのログにも記録する。 */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ResponseDto<ErrorDto>> handleMaxUploadSizeExceededException(
            MaxUploadSizeExceededException e) {
        String responseMessage = this.trace(e);
        log.error("Upload file size exceeded: ", e);
        return this.entity(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE", responseMessage, e);
    }

    /** AI サービスとの処理で報告されたエラーを、現在の公開契約の HTTP 400 と業務コードで返す。 */
    @ExceptionHandler(AiServerCommunicationException.class)
    protected ResponseEntity<ResponseDto<ErrorDto>> handleAiServerCommunicationException(
            AiServerCommunicationException e) {
        String responseMessage = this.trace(e);
        log.error("Ai Server Communication logic error: code={}, message={}", e.getErrorCode(), e.getMessage());

        return this.entity(HttpStatus.BAD_REQUEST, e.getErrorCode(), responseMessage, e);
    }

    /** 汎用の業務拒否を HTTP 400 と例外固有のコードで返す。コードと元のメッセージを処理ログに残す。 */
    @ExceptionHandler(BusinessException.class)
    protected ResponseEntity<?> handleBusinessException(BusinessException e) {
        String responseMessage = this.trace(e);
        log.error("Business logic error: code={}, message={}", e.getErrorCode(), e.getMessage());

        return this.entity(HttpStatus.BAD_REQUEST, e.getErrorCode(), responseMessage, e);
    }

    /** Spring Security のアクセス拒否を HTTP 403 と固定の公開コードに変換する。 */
    @ExceptionHandler(AccessDeniedException.class)
    protected ResponseEntity<ResponseDto<ErrorDto>> handleAccessDeniedException(AccessDeniedException e) {
        String responseMessage = this.trace(e);
        log.error("Access denied: ", e);
        return this.entity(HttpStatus.FORBIDDEN, "ACCESS_DENIED", responseMessage, e);
    }

    /** 帳簿を参照できない場合は既存のエラー形式で 404 を返し、理由を区別しない。 */
    @ExceptionHandler(AccountBookNotFoundException.class)
    protected ResponseEntity<ResponseDto<ErrorDto>> handleAccountBookNotFound(AccountBookNotFoundException error) {
        return this.entity(HttpStatus.NOT_FOUND, "", this.trace(error), error);
    }

    /** 永続化層の対象未検出を HTTP 404 と共通 DTO で通知する。特定の業務コードは設定しない。 */
    @ExceptionHandler(EntityNotFoundException.class)
    protected ResponseEntity<ResponseDto<ErrorDto>> handleEntityNotFoundException(EntityNotFoundException e) {
        String responseMessage = this.trace(e);
        log.error("Entity not found: ", e);
        return this.entity(HttpStatus.NOT_FOUND, "", responseMessage, e);
    }

    /** 専用ハンドラーに当てはまらない例外を記録し、既存の HTTP 500 応答に変換する。 */
    @ExceptionHandler(Exception.class)
    protected ResponseEntity<ResponseDto<ErrorDto>> exception(Exception e) {
        String responseMessage = this.trace(e);
        log.error("Exception occurred: ", e);
        return this.entity(HttpStatus.INTERNAL_SERVER_ERROR, "", responseMessage, e);
    }

    // 例外メッセージを既存の表記に整える。値が無い場合だけ例外の文字列表現を取得する。
    private String trace(Exception e) {
        String errorMessage = e.getMessage();
        // メッセージを優先し、補完の処理にも失敗した場合は固定文言で応答を作れるようにする。
        if (Objects.isNull(errorMessage)) {
            try {
                errorMessage = ExceptionUtil.convertStackTrace(e);
            } catch (Exception ex) {
                errorMessage = "Failed to read stack trace of exception.";
            }
        }
        return "Message <" + errorMessage + ">";
    }

    // 呼び出し元が選んだ HTTP ステータスとコードを共通 DTO に揃え、レスポンスエンティティを作る。
    private ResponseEntity<ResponseDto<ErrorDto>> entity(
            HttpStatus status, String errorCode, String responseMessage, Exception e) {
        ResponseDto<ErrorDto> errorVo = ResponseUtil.error(status.value(), responseMessage, errorCode, e, false);
        return new ResponseEntity<>(errorVo, null, status);
    }
}
