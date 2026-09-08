package com.cosine.stock.app.factor;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;

/**
 * 候选 config/metrics jsonb 编解码小工具（CandidateExe 专用——Owen 工具类不进
 * domain，app 层就地持有；写失败即编程错误 fail-fast）。
 */
final class CandidateJson {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private CandidateJson() {
    }

    /** jsonb 文本 → map（损坏 payload 按空表降级——读侧不炸契约）。 */
    static Map<String, Object> read(String json) {
        try {
            return JSON.readValue(json, MAP_TYPE);
        } catch (Exception e) {
            return Map.of();
        }
    }

    /** map → jsonb 文本。 */
    static String write(Map<String, Object> value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("candidate json serialize failed", e);
        }
    }
}
