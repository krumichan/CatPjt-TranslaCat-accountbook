package jp.co.translacat.global.utils;

import jp.co.translacat.global.dto.ErrorDto;
import jp.co.translacat.global.dto.RequestContextDto;
import jp.co.translacat.global.dto.ResponseDto;
import lombok.experimental.UtilityClass;
import org.springframework.http.HttpStatus;

import java.time.LocalDateTime;

/**
 * ResponseUtility 클래스
 * API 응답을 생성하는 공통 유틸리티 클래스.
 */
@UtilityClass
@SuppressWarnings("unchecked")
public class ResponseUtil {
    /* ===============================
     *  SUCCESS RESPONSE
     * =============================== */

    /**
     * body만 주는 기본 성공 응답
     */
    public <T> ResponseDto<T> ok(final T body) {
        return buildResponse(HttpStatus.OK.value(), HttpStatus.OK.getReasonPhrase(), body);
    }

    /**
     * status + body
     */
    public <T> ResponseDto<T> ok(final HttpStatus status, final T body) {
        return buildResponse(status.value(), status.getReasonPhrase(), body);
    }

    /**
     * resultCode + message + body (커스텀 성공)
     */
    public <T> ResponseDto<T> ok(final int resultCode, final String message, final T body) {
        return buildResponse(resultCode, message, body);
    }

    /**
     * 생성 성공 응답
     */
    public <T> ResponseDto<T> created(final T body) {
        return buildResponse(HttpStatus.CREATED.value(), HttpStatus.CREATED.getReasonPhrase(), body);
    }

    /**
     * 내용 없는 성공 응답
     */
    public ResponseDto<Void> noContent() {
        return buildResponse(HttpStatus.NO_CONTENT.value(), HttpStatus.NO_CONTENT.getReasonPhrase(), null);
    }

    /* ===============================
     *  ERROR RESPONSE
     * =============================== */

    /**
     * 요청 경로와 예외 종류로 공통 오류 응답 본문을 만든다.
     * 예외가 없으면 공통 코드가 빈 문자열이며, 디버그 플래그가 켜진 경우에만 예외 추적을 본문에 붙인다.
     */
    public <T> ResponseDto<T> error(int status, String message, Throwable th, boolean debug) {
        String path = ServletRequestUtil.getRequestURI();
        String errorCode = th == null ? "" : th.getClass().getSimpleName();

        ErrorDto errorDto = buildErrorDto(errorCode, path, th, debug);
        return buildResponse(status, message, (T) errorDto);
    }

    /**
     * 호출자가 정한 오류 코드를 예외 클래스명 대신 사용해 공통 JSON 응답을 만든다.
     * 현재 요청 경로를 넣고 추적 정보 포함 여부는 디버그 플래그를 따른다.
     */
    public <T> ResponseDto<T> error(int status, String message, String errorCode, Throwable th, boolean debug) {
        String path = ServletRequestUtil.getRequestURI();

        ErrorDto errorDto = buildErrorDto(errorCode, path, th, debug);
        return buildResponse(status, message, (T) errorDto);
    }

    /* ===============================
     *  PRIVATE CORE
     * =============================== */

    // 응답 봉투의 상태 코드, 본문과 생성 시각을 조립한다. 요청 컨텍스트가 없는 호출은 GUID도 비워 둔다.
    private <T> ResponseDto<T> buildResponse(Integer resultCode, String message, final T body) {
        // 같은 컨텍스트에서 GUID를 꺼내 응답의 두 값이 서로 다른 요청을 가리키지 않게 한다.
        RequestContextDto contextVo = ServletRequestUtil.getServletRequestContextVo();
        String guid = contextVo != null ? contextVo.getGuid() : null;

        return ResponseDto.<T>builder()
                .resultCode(resultCode)
                .message(message)
                .body(body)
                .contextVo(contextVo)
                .guid(guid)
                .createDate(LocalDateTime.now())
                .build();
    }

    private ErrorDto buildErrorDto(String errorCode, String path, Throwable th, boolean debug) {
        String trace = debug ? ExceptionUtil.convertStackTrace(th) : "";
        return new ErrorDto(errorCode, path, trace);
    }
}
