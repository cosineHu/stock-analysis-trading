package com.cosine.stock.infrastructure.provider.fuyao;

import com.cosine.stock.domain.market.AnomalyReason;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * fuyao 当日个股异动原因（endpoints-special-data.md §3/§4，票 M3-07）→
 * {@link AnomalyReason}。thscode canonical（畸形行跳过不中止整批）、
 * null = 未披露原样保留不补零（analysis_content/keyword_list 可空）、
 * keyword_list 数组逐元素文本化（非文本元素跳过）。
 */
public final class FuyaoAnomalyNormalizer {

    public List<AnomalyReason> normalize(JsonNode data) {
        List<AnomalyReason> rows = new ArrayList<>();
        if (data == null || !data.isObject()) {
            return rows;
        }
        for (JsonNode q : data.path("item")) {
            String thscode = FuyaoLimitUpPoolNormalizer.canonical(q);
            if (thscode == null) {
                continue;   // 缺 thscode / 畸形代码行跳过，不中止整批
            }
            rows.add(new AnomalyReason(
                    thscode,
                    FuyaoLimitUpPoolNormalizer.textOrNull(q, "stock_name"),
                    FuyaoLimitUpPoolNormalizer.textOrNull(q, "tag_name"),
                    clamp(FuyaoLimitUpPoolNormalizer.textOrNull(q, "analysis_content")),
                    keywords(q.get("keyword_list"))));
        }
        return rows;
    }

    /** keyword_list：null → null（未披露保留）；数组 → 文本列表（非文本元素跳过；
     *  长度护栏 ≤5 条 × 32 字符——上游文本进落库/SSE/外推三面的放大上界，审查收口）。 */
    static List<String> keywords(JsonNode node) {
        if (node == null || node.isNull() || !node.isArray()) {
            return null;
        }
        List<String> out = new ArrayList<>();
        for (JsonNode item : node) {
            if (item != null && !item.isNull() && item.isTextual()) {
                out.add(clamp(item.asText()));
                if (out.size() >= 5) {
                    break;
                }
            }
        }
        return out;
    }

    /** 上游解读文本上限 200 字符（超长截断留痕式降级——不进存储/出站放大链）。 */
    static String clamp(String text) {
        if (text == null || text.length() <= 200) {
            return text;
        }
        return text.substring(0, 200);
    }
}
