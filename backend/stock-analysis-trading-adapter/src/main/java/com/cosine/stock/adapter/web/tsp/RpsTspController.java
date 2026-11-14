package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.market.executor.RpsRotationExe;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 维度涨幅轮动矩阵（撤 RPS-501 GET 面；上游 api/rps.py get_rotation）：
 * days∈[7,30]（缺省 12，越界按上游 Query ge/le 语义 400）、kind=concept|industry、
 * level 1-3（仅 industry 有效）。数据不可用返回诚实空形（dates/columns 空 +
 * concept_count=0），不报错——上游即如此。
 */
@RestController
public class RpsTspController {

    private final RpsRotationExe rpsRotation;

    public RpsTspController(RpsRotationExe rpsRotation) {
        this.rpsRotation = rpsRotation;
    }

    @GetMapping("/api/rps/rotation")
    public Map<String, Object> rpsRotation(
            @RequestParam(required = false) Integer days,
            @RequestParam(required = false, defaultValue = "concept") String kind,
            @RequestParam(required = false) Integer level) {
        // 上游 Query ge=7 le=30 语义：越界 400（服务层另有防御性 clamp）
        if (days != null && (days < com.cosine.stock.app.market.executor.RpsRotationExe.DAYS_MIN
                || days > com.cosine.stock.app.market.executor.RpsRotationExe.DAYS_MAX)) {
            throw new com.alibaba.cola.exception.BizException("RPS-002",
                    "days 须在 7-30 之间，收到: " + days);
        }
        return rpsRotation.rotation(days, kind, level);
    }
}
