package com.cosine.stock.app.ai.expert;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;

import java.util.List;

/**
 * 专家结构化意见（票 M5-01 ③）：披露五元组（§10.7）的专家级子集
 * （数据覆盖率/置信度/风险提示；生成时间与模型标识在报告级 provenance 聚合）。
 *
 * <p>形态为 POJO 公开字段 + 默认构造（AgentScope 官方 structured-output 示例形态，
 * research 结论 2——schema 由 JsonSchemaUtils 的 victools Jackson 反射生成；
 * 字段描述经 {@code @JsonPropertyDescription}、必填经 {@code @JsonProperty(required)}
 * 写入 schema 约束——Jackson 对非 creator 属性不做反序列化强制，缺字段仍落 null，
 * 由 {@link ExpertAnalyst} 归一兜底）。
 *
 * <p>{@link #raw} 为兜底字段：{@code @JsonIgnore} 不进 schema、不由模型填写，
 * 仅由 {@link ExpertAnalyst} 在出口侧回填（剥离 think 后的原文）。
 */
public class ExpertOpinion {

    /** 置信度三档；解析 fail-closed：未知/空白一律 LOW。 */
    public enum Confidence {
        LOW, MEDIUM, HIGH;

        public static Confidence parse(String raw) {
            if (raw != null) {
                for (Confidence c : values()) {
                    if (c.name().equalsIgnoreCase(raw.trim())) {
                        return c;
                    }
                }
            }
            return LOW;
        }
    }

    @JsonProperty(required = true)
    @JsonPropertyDescription("专家标识，固定取值：technical/intel/risk/specialist 之一")
    public String expertId;

    @JsonProperty(required = true)
    @JsonPropertyDescription("一句话观点标题，不超过 30 字，不含思考过程")
    public String title;

    @JsonProperty(required = true)
    @JsonPropertyDescription("核心观点正文，200 字以内，只能引用给定数据，不得编造未提供的信息")
    public String viewpoint;

    @JsonProperty(required = true)
    @JsonPropertyDescription("置信度，只能取 low/medium/high 之一（小写）")
    public String confidence;

    @JsonProperty(required = true)
    @JsonPropertyDescription("数据覆盖率，0.0 到 1.0 之间的小数；数据不全时如实降低")
    public Double dataCoverage;

    @JsonProperty(required = true)
    @JsonPropertyDescription("风险提示列表，每条一句话，可为空列表")
    public List<String> risks;

    /** 兜底原文（结构化失败/出口留证），非模型输出字段，不进 schema。 */
    @JsonIgnore
    public String raw;

    /** 降级标记：true = 结构化失败或 LLM 调用失败的兜底意见（报告披露面据此标注专家缺失）。 */
    @JsonIgnore
    public transient boolean degraded;

    /** 置信度枚举视图（未知字符串 fail-closed 归 LOW）。 */
    public Confidence confidenceValue() {
        return Confidence.parse(confidence);
    }

    /** 覆盖率安全视图（null/越界归一 0.0..1.0）。 */
    public double coverage() {
        if (dataCoverage == null) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(1.0, dataCoverage));
    }
}
