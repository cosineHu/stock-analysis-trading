package com.cosine.stock.app.data.executor;

import com.cosine.stock.app.kline.executor.EnrichedUpdateExe;
import com.cosine.stock.app.kline.executor.EtfEnrichedUpdateExe;
import com.cosine.stock.client.util.SafeEcho;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 日K修补后的 enriched 依赖重算（M149，M137 审计 P2 尾巴「IntegrityRepair →
 * enriched 重算」）。
 *
 * <p><b>为什么必须有这一步</b>：修补只写原始日K分区（kline_daily / kline_etf_daily），
 * 而选股、回测、自选指标、监控真值全都优先读 enriched 分区（kline_daily_enriched）。
 * 只补原始面时，修补报告会变绿（扫描面只看原始分区），但分析面仍拿修补前的
 * 陈旧/缺失行——「修好了」与「算对了」之间断了一环。上游 {@code repository_state}
 * 的 revisions / {@code invalidate_daily_asset} 是同一环的另一种实现。
 *
 * <p><b>口径</b>：按<b>被触摸标的</b>重算（stock → {@link EnrichedUpdateExe}，
 * etf → {@link EtfEnrichedUpdateExe}）——两者都是「自标的全历史递推 + (symbol,date)
 * upsert」，重跑幂等；局部窗口重算会丢连板递推继承段，故不做窗口裁剪。index 无
 * enriched 生产面（本仓 {@code index_enriched} 由盘后管道另行产出），如实跳过并
 * 在结果里列出。
 *
 * <p><b>失败面</b>：单个资产族重算抛错不连坐另一族——错误按族收集进 {@code errors}，
 * 由调用方（修补报告）如实呈现；静默吞掉会让「报告绿但数据错」重现。
 *
 * <p><b>内存缓存</b>：查询侧 TtlMemo（自选日线兜底 60s、热力图/概况 60s 等）不在此
 * 失效——TTL 上限一分钟，最坏一分钟陈旧，不值得为此建跨切失效总线（登记边界）。
 */
@Component
public class IntegrityEnrichedRecompute {

    private static final Logger log = LoggerFactory.getLogger(IntegrityEnrichedRecompute.class);

    private static final String STOCK = "stock";
    private static final String ETF = "etf";

    private final EnrichedUpdateExe stockEnriched;
    private final EtfEnrichedUpdateExe etfEnriched;

    public IntegrityEnrichedRecompute(EnrichedUpdateExe stockEnriched,
                                      EtfEnrichedUpdateExe etfEnriched) {
        this.stockEnriched = stockEnriched;
        this.etfEnriched = etfEnriched;
    }

    /**
     * 按资产族重算 enriched。
     *
     * @param touchedByAsset 修补实际写入的标的（asset_type → symbols；空集合视为未触摸）
     * @return {@code {asset: {symbols, rows}, skipped_assets: [...], errors: [...]}}
     */
    public Map<String, Object> run(Map<String, ? extends Collection<String>> touchedByAsset) {
        Map<String, Object> result = new LinkedHashMap<>();
        List<String> skipped = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        if (touchedByAsset != null) {
            for (Map.Entry<String, ? extends Collection<String>> entry : touchedByAsset.entrySet()) {
                String asset = entry.getKey();
                List<String> symbols = entry.getValue() == null
                        ? List.of() : new ArrayList<>(entry.getValue());
                if (symbols.isEmpty()) {
                    continue;
                }
                try {
                    int rows = switch (asset == null ? "" : asset) {
                        case STOCK -> stockEnriched.sync(symbols);
                        case ETF -> etfEnriched.sync(symbols);
                        default -> -1;
                    };
                    if (rows < 0) {
                        skipped.add(asset);
                        continue;
                    }
                    Map<String, Object> part = new LinkedHashMap<>();
                    part.put("symbols", symbols.size());
                    part.put("rows", rows);
                    result.put(asset, part);
                    log.info("integrity repair: {} enriched recomputed ({} symbols, {} rows)",
                            asset, symbols.size(), rows);
                } catch (RuntimeException e) {
                    String message = SafeEcho.sanitize(
                            e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                    errors.add(asset + "：enriched 重算失败 " + message);
                    log.warn("integrity repair: {} enriched recompute failed: {}", asset, message);
                }
            }
        }
        if (!skipped.isEmpty()) {
            result.put("skipped_assets", List.copyOf(skipped));
        }
        if (!errors.isEmpty()) {
            result.put("errors", List.copyOf(errors));
        }
        return result;
    }
}
