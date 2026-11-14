package com.cosine.stock.app.monitor;

import com.cosine.stock.app.data.executor.GlobalKeyResolution;
import com.cosine.stock.app.data.executor.SystemDataSourceKeys;
import com.cosine.stock.domain.market.AnomalyReason;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoAnomalyNormalizer;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 异动解释层（票 M3-07，INTEGRATION-PLAN §10.10）：fuyao anomaly-analysis-stock
 * 官方解读拉取 + 告警发布前注入（{@link AlertReasonEnricher} 唯一实现）。
 *
 * <p><b>注入点设计（声明）</b>：{@code AlertEventPublisher.publish} canonical
 * 化后、落库/SSE/外推三步链之前调用 {@link #enrich}——单一发布口保证落库、
 * SSE strategy_alert 与 MONITOR_HIT 外推三面同带原因（同一段代码路径），
 * 引擎/dev trigger-ladder 全部覆盖；seed 演示数据（storeAndBroadcast）不富化。
 * 发布前（非发布后异步）注入是工单「外推/SSE 同带原因」验收的直接后果：
 * 发布后再异步补文案无法进入已推出去的载荷。
 *
 * <p><b>尽力而为语义（声明）</b>：任何失败（无 SYSTEM 密钥/3002 未就绪/
 * 网络错误/限流退避耗尽/畸形响应）→ 该标的降级为无原因，事件原样发布，
 * 绝不阻塞、绝不抛出；失败结果同样进缓存（负缓存），同一标的整个 TTL 窗内
 * 至多一次上游调用——「不重试风暴」的收口。<b>延迟上界（如实声明）</b>：
 * 富化复用 FuyaoClient 既有重试矩阵（10s 响应超时 + 4001 退避 ≤3 次），单冷
 * 标的最坏可达数十秒且同步发生在轮询线程的发布段——负缓存（300s/标的）+
 * cooldown + 每 tick 事件上限已限定频率与放大，票09 收口票再评估「enrich
 * 专用短超时/异步预取」预算收口。
 *
 * <p><b>缓存语义（声明）</b>：异动原因是「上游当日响应」（低频变化），与
 * bars/stage1 可变数据面不同——短 TTL 正缓存允许（LadderOfficialExe 同模式）。
 * TTL 默认 300s（app.monitor.anomaly.cache-ttl-sec，异动原因变化低频取保守值），
 * 按标的缓存（不同告警集共享重复标的命中）。
 *
 * <p>密钥边界：只走 SYSTEM 链（env FUYAO_API_KEY → sys_data_source_pool），
 * 绝不读用户密钥（票18 §9.7-C，LadderOfficialExe 同款）。
 */
@Component
public class AnomalyReasonExe implements AlertReasonEnricher {

    static final String ENV_FUYAO_KEY = "FUYAO_API_KEY";

    /** 上游单次批量上限（契约 1–50，超出 code=1003）。 */
    static final int UPSTREAM_BATCH_LIMIT = 50;

    /** 默认缓存 TTL（秒）：异动原因低频变化，保守 300s。 */
    public static final long DEFAULT_CACHE_TTL_SEC = 300;

    private static final Logger log = LoggerFactory.getLogger(AnomalyReasonExe.class);

    private final FuyaoClient fuyao;
    private final SystemDataSourceKeys systemKeys;
    private final Clock clock;
    private final long cacheTtlMs;

    private final FuyaoAnomalyNormalizer normalizer = new FuyaoAnomalyNormalizer();
    /** thscode → 缓存条目（正值 = 有原因；empty = 无原因/失败，同样占 TTL）。 */
    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();

    public AnomalyReasonExe(FuyaoClient fuyao,
                            SystemDataSourceKeys systemKeys,
                            Clock clock,
                            @Value("${app.monitor.anomaly.cache-ttl-sec:"
                                    + DEFAULT_CACHE_TTL_SEC + "}") long cacheTtlSec) {
        this.fuyao = fuyao;
        this.systemKeys = systemKeys;
        this.clock = clock;
        this.cacheTtlMs = Duration.ofSeconds(Math.max(1, cacheTtlSec)).toMillis();
    }

    @Override
    public void enrich(Map<String, Object> event) {
        try {
            doEnrich(event);
        } catch (RuntimeException e) {
            // 双保险（doEnrich 内部已逐段 catch）：富化故障绝不阻断告警主路径
            log.debug("anomaly reason enrich skipped: {}", e.getMessage());
        }
    }

    /** 单事件注入：message 追加「原因: {官方解读}」+ ext 三键（无原因原样返回）。 */
    private void doEnrich(Map<String, Object> event) {
        if (event == null) {
            return;
        }
        Object raw = event.get("symbol");
        String symbol = raw == null ? "" : String.valueOf(raw).trim();
        if (symbol.isEmpty()) {
            return;   // 无标的身份的事件（market/批量合并等）：无注入面
        }
        Optional<AnomalyReason> reason = reasonOf(symbol);
        if (reason.isEmpty()) {
            return;   // 无原因不补造（上游未披露/未就绪/失败）
        }
        AnomalyReason anomaly = reason.get();
        String content = anomaly.analysisContent();
        if (content != null && !content.isBlank()) {
            String message = event.get("message") == null ? "" : String.valueOf(event.get("message"));
            message = message.isBlank() ? "原因: " + content : message + " · 原因: " + content;
            event.put("message", message);
        }
        // ext 富化键（契约 AlertEvent [key: string]: unknown）——TSP 无该面，键名
        // 为本仓定义（abnormal_* 已被票06 自检标签占用，fuyao 官方面用 anomaly_*）
        event.put("anomaly_reason", content);
        event.put("anomaly_labels", anomaly.tagName());
        event.put("anomaly_keywords", anomaly.keywords());
    }

    /**
     * 单标的异动原因（TTL 缓存；负缓存防重试风暴）。多标的批量走
     * {@link #reasonsOf(List)}。
     */
    public Optional<AnomalyReason> reasonOf(String symbol) {
        if (symbol == null || symbol.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(reasonsOf(List.of(symbol)).get(symbol));
    }

    /**
     * 批量取数（≤50/批，超出切分——上游按去重前计数校验）。缓存命中标的
     * 不发起请求；一次调用只补拉缺失标的（并入单批，超出再切）。
     */
    public Map<String, AnomalyReason> reasonsOf(List<String> symbols) {
        long now = clock.millis();
        Map<String, AnomalyReason> out = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();
        for (String symbol : symbols) {
            if (symbol == null || symbol.isBlank()) {
                continue;
            }
            CacheEntry entry = cache.get(symbol);
            if (entry != null && now - entry.fetchedAtMs() < cacheTtlMs) {
                entry.reason().ifPresent(r -> out.put(symbol, r));
                continue;
            }
            missing.add(symbol);
        }
        if (!missing.isEmpty()) {
            fetchAndCache(missing, out);
            // 命中面回填（同调用内先缺失后取到的标的）
            for (String symbol : missing) {
                CacheEntry entry = cache.get(symbol);
                if (entry != null) {
                    entry.reason().ifPresent(r -> out.put(symbol, r));
                }
            }
        }
        return out;
    }

    /** 拉取 + 写缓存（成功与失败都占 TTL）；任何异常降级为无原因。 */
    private void fetchAndCache(List<String> missing, Map<String, AnomalyReason> out) {
        String key = fuyaoKey();
        if (key == null) {
            // 无 SYSTEM 密钥：异动原因面不可用（不报错不刷日志——每 TTL 一次静默空转）
            long now = clock.millis();
            for (String symbol : missing) {
                cache.put(symbol, new CacheEntry(now, Optional.empty()));
            }
            return;
        }
        try {
            for (int i = 0; i < missing.size(); i += UPSTREAM_BATCH_LIMIT) {
                List<String> batch = missing.subList(i, Math.min(i + UPSTREAM_BATCH_LIMIT, missing.size()));
                var data = fuyao.anomalyAnalysisStock(key, batch);
                long now = clock.millis();
                if (data.isEmpty()) {
                    // 3002 未就绪：负缓存（同 TTL 一次调用）
                    for (String symbol : batch) {
                        cache.put(symbol, new CacheEntry(now, Optional.empty()));
                    }
                    continue;
                }
                Map<String, AnomalyReason> bySymbol = new HashMap<>();
                for (AnomalyReason reason : normalizer.normalize(data.get())) {
                    bySymbol.putIfAbsent(reason.thscode(), reason);   // 多标签多行：首行胜出
                }
                for (String symbol : batch) {
                    AnomalyReason reason = bySymbol.get(symbol);
                    cache.put(symbol, new CacheEntry(now, Optional.ofNullable(reason)));
                    if (reason != null) {
                        out.put(symbol, reason);
                    }
                }
            }
        } catch (RuntimeException e) {
            // 1001/1003 调用方错误 / 4001 退避耗尽 / 网络失败：整体降级为无原因
            // （负缓存整批——不重试风暴；正常批量 ≤50 不会触发 1003，防御性兜底）
            log.info("anomaly reason fetch degraded (no reason injected): {}", e.getMessage());
            long now = clock.millis();
            for (String symbol : missing) {
                cache.put(symbol, new CacheEntry(now, Optional.empty()));
            }
        }
    }

    /** SYSTEM 链（票18）：env 优先 → 凭证池兜底；无用户密钥层。 */
    String fuyaoKey() {
        return GlobalKeyResolution.envThenPool(System.getenv(ENV_FUYAO_KEY),
                () -> systemKeys.plainValue("fuyao"));
    }

    /** 缓存条目（fetchedAtMs + 结果；empty = 无原因负缓存）。 */
    private record CacheEntry(long fetchedAtMs, Optional<AnomalyReason> reason) {
    }
}
