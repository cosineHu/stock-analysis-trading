package com.cosine.stock.adapter.web;

import com.alibaba.cola.dto.SingleResponse;
import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.AuthErrors;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Set;

/**
 * 全局 BizException 处理：凭证类错误 → 401，其余 → 400，统一 COLA Response 体。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Set<String> CREDENTIALS_ERROR_CODES =
            Set.of(AuthErrors.CREDENTIALS_INVALID, AuthErrors.ACCOUNT_LOCKED);

    @ExceptionHandler(BizException.class)
    public ResponseEntity<SingleResponse<Void>> onBizException(BizException e) {
        HttpStatus status = CREDENTIALS_ERROR_CODES.contains(e.getErrCode())
                ? HttpStatus.UNAUTHORIZED
                : HttpStatus.BAD_REQUEST;
        return ResponseEntity.status(status)
                .body(SingleResponse.buildFailure(e.getErrCode(), e.getMessage()));
    }
}
