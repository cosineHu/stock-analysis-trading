package com.cosine.stock.adapter.web;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.ErrorHttpStatus;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 全局 BizException 处理：错误码 → HTTP 状态查 {@link ErrorHttpStatus} 注册表
 * （client 侧单点知识，新域登记见该表 static 块），未登记码缺省 400。
 * 响应体在 COLA 字段（success/errCode/errMessage）之上附加 message/detail
 * 同值字段（票19，api-contract §1.2：TSP 前端读 j.detail ?? j.message 渲染错误
 * 提示），纯增量兼容，既有 COLA 消费方不受影响。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(BizException.class)
    public ResponseEntity<String> onBizException(BizException e) {
        HttpStatus status = switch (ErrorHttpStatus.of(e.getErrCode())) {
            case UNAUTHORIZED -> HttpStatus.UNAUTHORIZED;
            case FORBIDDEN -> HttpStatus.FORBIDDEN;
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            case CONFLICT -> HttpStatus.CONFLICT;
            case TOO_MANY_REQUESTS -> HttpStatus.TOO_MANY_REQUESTS;
            case BAD_REQUEST -> HttpStatus.BAD_REQUEST;
        };
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", false);
        body.put("errCode", e.getErrCode());
        body.put("errMessage", e.getMessage());
        body.put("message", e.getMessage());
        body.put("detail", e.getMessage());
        // 手工序列化 + 显式 content-type：SSE 预检（Accept: text/event-stream）场景下
        // Map 反射写会因内容协商失败变 500 空体（票 M4-03，TSP {detail} 形状须可写）
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(toJson(body));
    }

    private static String toJson(Map<String, Object> body) {
        try {
            return new ObjectMapper().writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            return "{\"success\":false,\"message\":\"error serialization failed\"}";
        }
    }
}
