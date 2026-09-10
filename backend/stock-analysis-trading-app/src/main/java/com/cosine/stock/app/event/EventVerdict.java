package com.cosine.stock.app.event;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * 事件影响 AI 分析结构化输出（票 M8-02，spec Q3）：单轮 LLM 对单事件出
 * 影响评估。字段公开可空——结构化绑定失败走降级面（ExpertOpinion 同款）。
 */
public class EventVerdict {

    /** 影响方向：利好 / 利空 / 中性。 */
    public String direction;
    /** 影响力度 1-5（5 最强）。 */
    public Integer intensity;
    @JsonProperty("beneficiary_sectors")
    public List<String> beneficiarySectors = List.of();
    @JsonProperty("adverse_sectors")
    public List<String> adverseSectors = List.of();
    /** 逻辑链（一段话：事件→传导路径→影响）。 */
    @JsonProperty("logic_chain")
    public String logicChain;
    /** 置信度自评：LOW / MEDIUM / HIGH。 */
    public String confidence;
    public String riskNotice;

    /** 结构化绑定失败降级面（true 时 logic_chain 承载降级说明，rawText 存剥离 think 原文）。 */
    public transient boolean degraded;
    public transient String rawText;

    /** intensity 钳制 1..5（null→null）。 */
    public Integer clampedIntensity() {
        if (intensity == null) {
            return null;
        }
        return Math.max(1, Math.min(5, intensity));
    }

    /** confidence 归一大写枚举（未知/空 → LOW）。 */
    public String normalizedConfidence() {
        if (confidence == null || confidence.isBlank()) {
            return "LOW";
        }
        switch (confidence.trim().toUpperCase()) {
            case "MEDIUM", "HIGH" -> {
                return confidence.trim().toUpperCase();
            }
            default -> {
                return "LOW";
            }
        }
    }
}
