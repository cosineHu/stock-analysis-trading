package com.cosine.stock.app.ai.expert;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M5-01 ④：2.0.2 schema 串行预热的纯逻辑面——预热产物形状、幂等复用、
 * 兜底字段 raw 不进 schema。纯 JVM（victools 随 agentscope-core 在 classpath），不调 LLM。
 */
class ExpertOpinionSchemaWarmupTest {

    @Test
    void warmupIsIdempotentAndShared() {
        JsonNode first = new ExpertAnalyst(null, "technical", "").warmUpSchema();
        JsonNode second = new ExpertAnalyst(null, "intel", "").warmUpSchema();
        assertThat(first).isNotNull();
        assertThat(second).isSameAs(first);   // 缓存复用：全应用一次生成
    }

    @Test
    void schemaCoversFiveWireFieldsButNotRawFallback() {
        JsonNode schema = new ExpertAnalyst(null, "technical", "").warmUpSchema();
        JsonNode properties = schema.get("properties");
        assertThat(properties).isNotNull();
        for (String field : new String[]{"expertId", "title", "viewpoint", "confidence", "dataCoverage", "risks"}) {
            assertThat(properties.has(field)).as("schema 应含字段 %s", field).isTrue();
        }
        // raw 为 @JsonIgnore 兜底字段：不得出现在模型可见 schema 中
        assertThat(properties.has("raw")).isFalse();
    }

    @Test
    void wireFieldsAreSchemaRequired() {
        // @JsonProperty(required=true) + victools RESPECT_JSONPROPERTY_REQUIRED：
        // 六个线字段进 schema required（Jackson 对非 creator 属性不做反序列化强制，缺字段落 null 由门面归一）
        JsonNode schema = new ExpertAnalyst(null, "technical", "").warmUpSchema();
        JsonNode required = schema.get("required");
        assertThat(required).isNotNull();
        for (String field : new String[]{"expertId", "title", "viewpoint", "confidence", "dataCoverage", "risks"}) {
            boolean found = false;
            for (JsonNode name : required) {
                if (field.equals(name.asText())) {
                    found = true;
                    break;
                }
            }
            assertThat(found).as("required 应含 %s", field).isTrue();
        }
        assertThat(required.toString()).doesNotContain("raw");
    }

    @Test
    void confidenceDescriptionCarriesEnumConstraint() {
        // 置信度约束写入 description（research 落地建议 2）
        JsonNode schema = new ExpertAnalyst(null, "technical", "").warmUpSchema();
        JsonNode description = schema.at("/properties/confidence/description");
        assertThat(description.isMissingNode()).isFalse();
        assertThat(description.asText()).contains("low").contains("medium").contains("high");
    }

    @Test
    void confidenceParseFailsClosedToLow() {
        assertThat(ExpertOpinion.Confidence.parse("high")).isEqualTo(ExpertOpinion.Confidence.HIGH);
        assertThat(ExpertOpinion.Confidence.parse(" MEDIUM ")).isEqualTo(ExpertOpinion.Confidence.MEDIUM);
        assertThat(ExpertOpinion.Confidence.parse("unknown")).isEqualTo(ExpertOpinion.Confidence.LOW);
        assertThat(ExpertOpinion.Confidence.parse(null)).isEqualTo(ExpertOpinion.Confidence.LOW);
    }

    @Test
    void coverageClampsToUnitInterval() {
        ExpertOpinion opinion = new ExpertOpinion();
        opinion.dataCoverage = 1.7;
        assertThat(opinion.coverage()).isEqualTo(1.0);
        opinion.dataCoverage = -0.5;
        assertThat(opinion.coverage()).isEqualTo(0.0);
        opinion.dataCoverage = null;
        assertThat(opinion.coverage()).isEqualTo(0.0);
    }
}
