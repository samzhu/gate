package io.github.samzhu.gate.exception;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.samzhu.gate.model.GatewayError;

/**
 * 全域異常處理器
 *
 * <p>處理進入 MVC 例外解析流程的錯誤。安全過濾器提前拒絕的請求由 Spring Security 回應。
 * 此處回傳與 Anthropic API 相容的錯誤格式，
 * 確保 Claude Code CLI 和其他用戶端能正確解析錯誤。
 *
 * <p>處理的異常類型：
 * <ul>
 *   <li>{@code AuthenticationException} - 401 Unauthorized（JWT 驗證失敗）</li>
 *   <li>{@code AccessDeniedException} - 403 Forbidden（權限不足）</li>
 *   <li>{@code CallNotPermittedException} - 503 Service Unavailable（熔斷器開路）</li>
 *   <li>{@code IllegalStateException} - 503/500（配置錯誤）</li>
 *   <li>{@code Exception} - 500 Internal Server Error（未預期錯誤）</li>
 * </ul>
 *
 * @see GatewayError
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    /** 建立無狀態的 MVC 例外處理器，供各請求共用。 */
    public GlobalExceptionHandler() {}

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /**
     * 處理認證異常。
     *
     * @param e 由 MVC 交付的例外
     * @return 401 與身分驗證錯誤
     */
    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<GatewayError> handleAuthenticationException(AuthenticationException e) {
        log.warn("身分驗證失敗 type={}", e.getClass().getSimpleName());
        return ResponseEntity
            .status(HttpStatus.UNAUTHORIZED)
            .body(GatewayError.authenticationError("Invalid or expired access token"));
    }

    /**
     * 處理授權異常。
     *
     * @param e 由 MVC 交付的例外
     * @return 403 與權限錯誤
     */
    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<GatewayError> handleAccessDeniedException(AccessDeniedException e) {
        log.warn("存取遭拒 type={}", e.getClass().getSimpleName());
        return ResponseEntity
            .status(HttpStatus.FORBIDDEN)
            .body(GatewayError.permissionError("Access denied"));
    }

    /**
     * 處理 Circuit Breaker 開路異常。
     *
     * @param e 由 MVC 交付的例外
     * @return 503 與暫時無法服務的提示
     */
    @ExceptionHandler(CallNotPermittedException.class)
    public ResponseEntity<GatewayError> handleCircuitBreakerOpen(CallNotPermittedException e) {
        log.warn("斷路器已開啟，暫停呼叫上游 type={}", e.getClass().getSimpleName());
        return ResponseEntity
            .status(HttpStatus.SERVICE_UNAVAILABLE)
            .body(GatewayError.overloadedError("LLM service is temporarily unavailable. Please retry later."));
    }

    /**
     * 處理服務狀態異常。
     *
     * @param e 由 MVC 交付的例外
     * @return 金鑰設定異常時為 503，其他狀態異常為 500
     */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<GatewayError> handleIllegalStateException(IllegalStateException e) {
        log.error("服務狀態異常 type={}", e.getClass().getSimpleName());
        if (e.getMessage() != null && e.getMessage().contains("API key")) {
            return ResponseEntity
                .status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(GatewayError.apiError("Service configuration error"));
        }
        return ResponseEntity
            .status(HttpStatus.INTERNAL_SERVER_ERROR)
            .body(GatewayError.apiError("Internal server error"));
    }

    /**
     * 處理其他未預期異常。
     *
     * @param e 由 MVC 交付的例外
     * @return 500 與不含內部例外資訊的通用錯誤
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<GatewayError> handleGenericException(Exception e) {
        log.error("處理請求時發生未預期錯誤 type={}", e.getClass().getSimpleName());
        return ResponseEntity
            .status(HttpStatus.INTERNAL_SERVER_ERROR)
            .body(GatewayError.apiError("Internal server error"));
    }
}
