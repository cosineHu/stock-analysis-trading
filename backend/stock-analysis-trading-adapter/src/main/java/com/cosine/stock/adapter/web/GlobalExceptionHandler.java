package com.cosine.stock.adapter.web;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.AlertErrors;
import com.cosine.stock.client.exception.AuthErrors;
import com.cosine.stock.client.exception.MonitorErrors;
import com.cosine.stock.client.exception.WatchlistErrors;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 全局 BizException 处理：凭证类错误 → 401，watchlist 路径定位不存在
 * （TSP KeyError 语义）→ 404，其余 → 400。
 * 响应体在 COLA 字段（success/errCode/errMessage）之上附加 message/detail
 * 同值字段（票19，api-contract §1.2：TSP 前端读 j.detail ?? j.message 渲染错误
 * 提示），纯增量兼容，既有 COLA 消费方不受影响。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Set<String> CREDENTIALS_ERROR_CODES =
            Set.of(AuthErrors.CREDENTIALS_INVALID, AuthErrors.ACCOUNT_LOCKED);

    /** 路径定位资源不存在（票 M3-01：TSP watchlist KeyError → HTTPException 404；
     *  票 M3-04：alerts 按 ts 删除未命中（TSP HTTPException 404「记录不存在」）。 */
    private static final Set<String> NOT_FOUND_ERROR_CODES =
            Set.of(WatchlistErrors.SYMBOL_NOT_FOUND, WatchlistErrors.GROUP_NOT_FOUND,
                    AlertErrors.ALERT_NOT_FOUND);

    /** 冲突（票 M3-08：批次托管规则改删——TSP monitor_rules.py HTTPException 409
     *  「该规则由持仓提醒页托管」同语义映射，与既有 401/404 集合同风格）。 */
    private static final Set<String> CONFLICT_ERROR_CODES =
            Set.of(MonitorErrors.LOT_CUSTODY);

    @ExceptionHandler(BizException.class)
    public ResponseEntity<Map<String, Object>> onBizException(BizException e) {
        HttpStatus status = CREDENTIALS_ERROR_CODES.contains(e.getErrCode())
                ? HttpStatus.UNAUTHORIZED
                : NOT_FOUND_ERROR_CODES.contains(e.getErrCode())
                ? HttpStatus.NOT_FOUND
                : CONFLICT_ERROR_CODES.contains(e.getErrCode())
                ? HttpStatus.CONFLICT
                : HttpStatus.BAD_REQUEST;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", false);
        body.put("errCode", e.getErrCode());
        body.put("errMessage", e.getMessage());
        body.put("message", e.getMessage());
        body.put("detail", e.getMessage());
        return ResponseEntity.status(status).body(body);
    }
}
