package com.tokit.global.exception;

import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.ServletRequestBindingException;
import com.tokit.global.dto.ApiResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.BindException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.nio.file.AccessDeniedException;

@RestControllerAdvice
@Slf4j
public class GlobalExceptionHandler {

    /**
     * javax.validation.Valid 또는 @Validated 바인딩 에러가 발생할 때
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    protected ResponseEntity<ApiResponse<Object>> handleMethodArgumentNotValidException(MethodArgumentNotValidException e) {
        log.error("handleMethodArgumentNotValidException", e);
        String message = e.getBindingResult().getFieldErrors().get(0).getDefaultMessage();
        ApiResponse<Object> response = ApiResponse.error(ErrorCode.INVALID_INPUT_VALUE.getStatus().value(), message);
        return new ResponseEntity<>(response, ErrorCode.INVALID_INPUT_VALUE.getStatus());
    }

    /**
     * @ModelAttribute 바인딩 에러가 발생할 때
     */
    @ExceptionHandler(BindException.class)
    protected ResponseEntity<ApiResponse<Object>> handleBindException(BindException e) {
        log.error("handleBindException", e);
        String message = e.getBindingResult().getFieldErrors().get(0).getDefaultMessage();
        ApiResponse<Object> response = ApiResponse.error(ErrorCode.INVALID_INPUT_VALUE.getStatus().value(), message);
        return new ResponseEntity<>(response, ErrorCode.INVALID_INPUT_VALUE.getStatus());
    }

    /**
     * enum type 일치하지 않아 binding 못할 경우 발생
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    protected ResponseEntity<ApiResponse<Object>> handleMethodArgumentTypeMismatchException(MethodArgumentTypeMismatchException e) {
        log.error("handleMethodArgumentTypeMismatchException", e);
        ApiResponse<Object> response = ApiResponse.error(ErrorCode.INVALID_TYPE_VALUE.getStatus().value(), e.getMessage());
        return new ResponseEntity<>(response, ErrorCode.INVALID_TYPE_VALUE.getStatus());
    }

    /**
     * 지원하지 않은 HTTP method 호출 할 경우 발생
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    protected ResponseEntity<ApiResponse<Object>> handleHttpRequestMethodNotSupportedException(HttpRequestMethodNotSupportedException e) {
        log.error("handleHttpRequestMethodNotSupportedException", e);
        ApiResponse<Object> response = ApiResponse.error(ErrorCode.METHOD_NOT_ALLOWED.getStatus().value(), e.getMessage());
        return new ResponseEntity<>(response, ErrorCode.METHOD_NOT_ALLOWED.getStatus());
    }

    /**
     * Authentication 객체가 필요한 권한을 보유하지 않았을 때 발생
     */
    @ExceptionHandler(AccessDeniedException.class)
    protected ResponseEntity<ApiResponse<Object>> handleAccessDeniedException(AccessDeniedException e) {
        log.error("handleAccessDeniedException", e);
        ApiResponse<Object> response = ApiResponse.error(ErrorCode.HANDLE_ACCESS_DENIED.getStatus().value(), e.getMessage());
        return new ResponseEntity<>(response, ErrorCode.HANDLE_ACCESS_DENIED.getStatus());
    }

    /**
     * 비즈니스 로직 상의 에러가 발생할 때
     */
    @ExceptionHandler(BusinessException.class)
    protected ResponseEntity<ApiResponse<Object>> handleBusinessException(final BusinessException e) {
        log.error("handleBusinessException", e);
        final ErrorCode errorCode = e.getErrorCode();
        final ApiResponse<Object> response = ApiResponse.error(errorCode.getStatus().value(), e.getMessage());
        return new ResponseEntity<>(response, errorCode.getStatus());
    }

    /**
     * 잔고 부족처럼 서비스가 요청을 거절할 때. 서버 장애가 아니므로 500으로 내보내지 않는다.
     */
    @ExceptionHandler(IllegalArgumentException.class)
    protected ResponseEntity<ApiResponse<Object>> handleIllegalArgumentException(IllegalArgumentException e) {
        log.warn("Request rejected: {}", e.getMessage(), e);
        return error(ErrorCode.INVALID_INPUT_VALUE, e.getMessage());
    }

    /** 필수 헤더·파라미터 누락, 해석할 수 없는 본문 */
    @ExceptionHandler({ServletRequestBindingException.class, HttpMessageNotReadableException.class})
    protected ResponseEntity<ApiResponse<Object>> handleMalformedRequest(Exception e) {
        log.warn("Malformed request: {}", e.getMessage());
        return error(ErrorCode.INVALID_INPUT_VALUE, "요청 형식이 올바르지 않습니다.");
    }

    @ExceptionHandler(NoResourceFoundException.class)
    protected ResponseEntity<ApiResponse<Object>> handleNoResource(NoResourceFoundException e) {
        return error(ErrorCode.ENTITY_NOT_FOUND, "요청한 경로를 찾을 수 없습니다.");
    }

    private ResponseEntity<ApiResponse<Object>> error(ErrorCode code, String message) {
        return new ResponseEntity<>(ApiResponse.error(code.getStatus().value(), message), code.getStatus());
    }

    /**
     * 그 외 모든 예외 처리. 예외 메시지에는 SQL이나 내부 주소가 담길 수 있어 응답에 싣지 않는다.
     */
    @ExceptionHandler(Exception.class)
    protected ResponseEntity<ApiResponse<Object>> handleException(Exception e) {
        log.error("handleException", e);
        ApiResponse<Object> response = ApiResponse.error(ErrorCode.INTERNAL_SERVER_ERROR.getStatus().value(),
                "일시적인 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.");
        return new ResponseEntity<>(response, ErrorCode.INTERNAL_SERVER_ERROR.getStatus());
    }
}
