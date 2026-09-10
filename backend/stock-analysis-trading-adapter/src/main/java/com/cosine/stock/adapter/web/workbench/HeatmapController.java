package com.cosine.stock.adapter.web.workbench;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.heatmap.HeatmapQryExe;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 板块热度热力图端点（票 M8-03，spec 冻结契约）：GET /api/heatmap/sectors?tag=。
 * 响应键 {@code generated_at/degraded/tag/sectors/note}，sectors[] 行
 * {@code name/code/temp/change_pct/member_count/top_gainer/top_loser}（snake_case
 * 行键在 exe record 经 @JsonProperty 映射）。tag 合法值
 * {@code concept|industry|region|feature}——非法 400（HEAT-001，注册表免登记走
 * 缺省 400 面）；缺省 industry。降级面为 200 + degraded=true（M7 模式，无 5xx）。
 */
@RestController
@RequestMapping("/api/heatmap")
public class HeatmapController {

    private final HeatmapQryExe heatmap;

    public HeatmapController(HeatmapQryExe heatmap) {
        this.heatmap = heatmap;
    }

    /** 板块热度面（60s TTL 缓存内直返；tag 缺省 industry）。 */
    @GetMapping("/sectors")
    public Map<String, Object> sectors(@RequestParam(required = false) String tag) {
        String normalized = HeatmapQryExe.normalizeTag(tag);
        if (normalized == null) {
            throw new BizException("HEAT-001", "tag 必须为 concept|industry|region|feature");
        }
        return toPayload(heatmap.sectors(normalized));
    }

    private static Map<String, Object> toPayload(HeatmapQryExe.HeatmapView view) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("generated_at", view.generatedAt());
        resp.put("degraded", view.degraded());
        resp.put("tag", view.tag());
        resp.put("sectors", view.sectors());
        resp.put("note", view.note());
        return resp;
    }
}
