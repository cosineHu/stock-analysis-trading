package com.cosine.stock.app.paper;

import com.cosine.stock.app.pipeline.PipelineCompletionListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 模拟盘盘后结算挂点（票04；对偶上游 daily_pipeline.py paper_settle 阶段
 * :760-800——「数据刚定版正是结算时机」同语义）：管道成功回调 →
 * 遍历全部用户 × 全部账户 {@code settle_day(tradeDate)}。
 *
 * <ul>
 *   <li>结算幂等（重跑同日安全，上游 settle_day :951 同语义）；</li>
 *   <li>无请求上下文：userId 从账本路径枚举（listUserIds，非身份借用）；</li>
 *   <li>单账户失败不中断整体（软失败留日志，上游 :789-800 同语义）；</li>
 *   <li>回调面：异常只记日志不抛（GuardianDailyScheduler 同款约束）。</li>
 * </ul>
 */
@Component
public class PaperSettleScheduler implements PipelineCompletionListener {

    private static final Logger log = LoggerFactory.getLogger(PaperSettleScheduler.class);

    private final PaperAccountStore store;
    private final PaperOrderExe orders;

    public PaperSettleScheduler(PaperAccountStore store, PaperOrderExe orders) {
        this.store = store;
        this.orders = orders;
    }

    @Override
    public void onPipelineSucceeded(String jobName, LocalDate tradeDate) {
        try {
            settleAll(tradeDate);
        } catch (Exception e) {
            log.warn("paper settle failed: {}",
                    com.cosine.stock.client.util.SafeEcho.sanitize(e.toString()));
        }
    }

    /** 全量结算入口（管道回调 + 手工重放共用；包内可测）。 */
    Map<String, Object> settleAll(LocalDate tradeDate) {
        String day = tradeDate.toString();
        int accounts = 0;
        int filled = 0;
        int expired = 0;
        int corpActions = 0;
        for (Long userId : store.listUserIds()) {
            for (String accountId : store.listAccountIds(userId)) {
                try {
                    Map<String, Object> summary = orders.settleDay(userId, day, accountId);
                    accounts++;
                    filled += summary.get("filled") instanceof Number n ? n.intValue() : 0;
                    expired += summary.get("expired") instanceof Number n ? n.intValue() : 0;
                    corpActions += summary.get("corp_actions") instanceof Number n ? n.intValue() : 0;
                } catch (Exception e) {
                    log.warn("paper settle {} for user {}: {}", accountId, userId,
                            com.cosine.stock.client.util.SafeEcho.sanitize(e.toString()));
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("date", day);
        out.put("accounts", accounts);
        out.put("filled", filled);
        out.put("expired", expired);
        out.put("corp_actions", corpActions);
        if (accounts > 0) {
            log.info("paper settle: {}", out);
        }
        return out;
    }
}
