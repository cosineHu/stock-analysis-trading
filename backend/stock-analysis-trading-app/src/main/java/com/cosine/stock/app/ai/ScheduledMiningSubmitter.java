package com.cosine.stock.app.ai;

import com.cosine.stock.app.mining.MiningRunExe;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 周度自动挖掘的提交适配（票 M5-04）：调度面（无请求上下文、可单测缝）→
 * {@link MiningRunExe#submit} 归口。source 固定 "scheduled"（V20 source 契约枚举
 * 合法值），force=false（签名去重生效——同参 run 在跑即 SIGNATURE_ACTIVE 语义）。
 */
@Component
public class ScheduledMiningSubmitter implements ReportScheduler.MiningSubmitter {

    private final MiningRunExe miningRunExe;

    public ScheduledMiningSubmitter(MiningRunExe miningRunExe) {
        this.miningRunExe = miningRunExe;
    }

    @Override
    public String submit(long userId, Map<String, Object> request, String source, boolean force) {
        return miningRunExe.submit(userId, request, source, force);
    }
}
