package com.cosine.stock.app.ai.analyze;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * AI 按需分析 NDJSON 事件工厂（票01；上游 ndjson 协议逐键）：
 * {@code meta → delta* → done | error}（error 终态无 done）+ 空闲
 * {@code ping}。全部 snake_case，前端逐行 JSON.parse 后按 type 分支。
 */
public final class AiAnalyzeEvents {

    private AiAnalyzeEvents() {
    }

    public static Map<String, Object> metaFinancial(String symbol, String summary, int periods) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("type", "meta");
        meta.put("symbol", symbol);
        meta.put("summary", summary);
        meta.put("periods", periods);
        return meta;
    }

    public static Map<String, Object> metaStock(String symbol, String summary,
                                                Map<String, Object> levels, Double close) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("type", "meta");
        meta.put("symbol", symbol);
        meta.put("summary", summary);
        meta.put("levels", levels);
        meta.put("close", close);
        return meta;
    }

    public static Map<String, Object> metaRecap(String asOf, Double emotionScore,
                                                String emotionLabel, String summary) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("type", "meta");
        meta.put("as_of", asOf);
        meta.put("emotion_score", emotionScore);
        meta.put("emotion_label", emotionLabel);
        meta.put("summary", summary);
        return meta;
    }

    /** 轮动分析 meta（上游 analyze_rotation_stream 的 {type,days,summary} 面）。 */
    public static Map<String, Object> metaRotation(int days, String summary) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("type", "meta");
        meta.put("days", days);
        meta.put("summary", summary);
        return meta;
    }

    public static Map<String, Object> delta(String content) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "delta");
        event.put("content", content);
        return event;
    }

    public static Map<String, Object> done() {
        return Map.of("type", "done");
    }

    public static Map<String, Object> error(String message) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "error");
        event.put("message", message);
        return event;
    }

    public static Map<String, Object> ping() {
        return Map.of("type", "ping");
    }
}
