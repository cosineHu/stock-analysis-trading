package com.cosine.stock.app.heatmap;

import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 板块热度热力图聚合查询（票 M8-03，spec Q4）：fuyao THS 指数目录（四 tag）→
 * 指数行情快照批量取涨跌幅 → 板块温度。<b>MVP 等权</b>：温度=板块指数快照
 * {@code price_change_ratio_pct}（成分涨跌加权均值留后续——需逐板块成分下钻，
 * fuyao 动态限流，批量优先原则禁止请求风暴）。60s TTL 内存缓存（M7
 * UpstreamCheckpointQryExe 同款模式，按 tag 分行）。
 *
 * <p>降级（M7 模式）：无 FUYAO_API_KEY / 上游失败 / 结果空 →
 * {@code 200 + degraded=true + 空 sectors + note}，<b>绝不抛 5xx</b>。
 * exe 层对非法 tag 宽容（校验在 controller 层——400 面；此处如实返回
 * degraded 形态兜底，不抛异常）。
 */
@Component
public class HeatmapQryExe {

    private static final Logger log = LoggerFactory.getLogger(HeatmapQryExe.class);

    /** 合法 tag（spec 冻结四值，controller 校验同源）。 */
    public static final Set<String> TAGS = Set.of("concept", "industry", "region", "feature");

    /** 本仓 tag → fuyao wire tag（endpoints-index.md §1 枚举，大小写不敏感）。 */
    private static final Map<String, String> WIRE_TAGS = Map.of(
            "concept", "cn_concept",
            "industry", "industry",
            "region", "region",
            "feature", "tszs");

    /** 快照批量分片大小（批量优先 vs 未知上游单次上限/URL 长度的折中）。 */
    static final int SNAPSHOT_CHUNK = 50;

    private final FuyaoClient fuyao;
    private final Supplier<Optional<String>> fuyaoKey;
    private final long cacheTtlMillis;

    private final Map<String, CacheLine> cache = new ConcurrentHashMap<>();

    @Autowired
    public HeatmapQryExe(FuyaoClient fuyao,
                         @Value("${FUYAO_API_KEY:}") String fuyaoApiKey,
                         @Value("${app.heatmap.cache-ttl-seconds:60}") long cacheTtlSeconds) {
        this(fuyao, () -> Optional.ofNullable(
                fuyaoApiKey == null || fuyaoApiKey.isBlank() ? null : fuyaoApiKey), cacheTtlSeconds);
    }

    /** 测试直注形态（key Supplier 注入避免真实上游；TTL 可注入便于快照测试）。 */
    HeatmapQryExe(FuyaoClient fuyao, Supplier<Optional<String>> fuyaoKey, long cacheTtlMillis) {
        this.fuyao = fuyao;
        this.fuyaoKey = fuyaoKey;
        this.cacheTtlMillis = cacheTtlMillis;
    }

    /**
     * 单板块行（spec 冻结契约 sectors[] 键序：name/code/temp/change_pct/
     * member_count/top_gainer/top_loser）。snake_case 键经 {@code @JsonProperty}
     * 显式映射——Jackson3 按 accessor 名序列化 record，不加注解会输出 camelCase
     * 偏离契约（M7 实测教训）。MVP：temp=change_pct 等权；member_count 目录字段
     * 不存在、top_gainer/top_loser 需成分下钻——三者如实 null（契约允许）。
     */
    public record SectorView(String name, String code, Double temp,
                             @JsonProperty("change_pct") Double changePct,
                             @JsonProperty("member_count") Integer memberCount,
                             @JsonProperty("top_gainer") String topGainer,
                             @JsonProperty("top_loser") String topLoser) {
    }

    /** 聚合面（契约顶层键在 controller 转 snake_case：generated_at/tag/note）。 */
    public record HeatmapView(String generatedAt, boolean degraded, String tag,
                              List<SectorView> sectors, String note) {
    }

    /** tag 归一化（小写去空白）；非法/缺失返回 null（controller 据此 400）。 */
    public static String normalizeTag(String tag) {
        if (tag == null) {
            return null;
        }
        String normalized = tag.trim().toLowerCase();
        return TAGS.contains(normalized) ? normalized : null;
    }

    /** TTL 内命中该 tag 缓存行；否则现算。 */
    public HeatmapView sectors(String tag) {
        String normalized = normalizeTag(tag);
        if (normalized == null) {
            // exe 层宽容：非法 tag 不抛（controller 层已 400 把守），如实 degraded 形态
            return new HeatmapView(Instant.now().toString(), true, tag, List.of(),
                    "未知 tag（合法值 concept|industry|region|feature）");
        }
        CacheLine line = cache.get(normalized);
        if (line != null && System.currentTimeMillis() - line.builtAt < cacheTtlMillis) {
            return line.view;
        }
        return buildAndCache(normalized);
    }

    private synchronized HeatmapView buildAndCache(String tag) {
        CacheLine line = cache.get(tag);
        if (line != null && System.currentTimeMillis() - line.builtAt < cacheTtlMillis) {
            return line.view;   // 双检：等锁期间他线程已重建
        }
        HeatmapView view = build(tag);
        cache.put(tag, new CacheLine(view, System.currentTimeMillis()));
        return view;
    }

    private HeatmapView build(String tag) {
        Optional<String> key = fuyaoKey.get();
        if (key.isEmpty()) {
            return degraded(tag, "未配置 FUYAO_API_KEY——热力图降级空态（配置后自动恢复）");
        }
        try {
            Optional<JsonNode> catalog = fuyao.thsIndexCatalog(key.get(), WIRE_TAGS.get(tag));
            if (catalog.isEmpty()) {
                return degraded(tag, "上游板块目录未就绪（未就绪语义）——稍后重试");
            }
            // 目录：code → name（item[] 仅 thscode/name 两字段，无成员数）
            Map<String, String> names = new LinkedHashMap<>();
            for (JsonNode item : catalog.get().path("item")) {
                String code = item.path("thscode").asText(null);
                if (code != null && !code.isBlank()) {
                    names.putIfAbsent(code, item.path("name").asText(code));
                }
            }
            if (names.isEmpty()) {
                return degraded(tag, "上游板块目录为空（tag=" + tag + "）");
            }
            // 指数行情快照：批量分片取 price_change_ratio_pct（PriceSnapshotItem 字段）
            Map<String, Double> changePct = new LinkedHashMap<>();
            List<String> codes = new ArrayList<>(names.keySet());
            for (int i = 0; i < codes.size(); i += SNAPSHOT_CHUNK) {
                List<String> chunk = codes.subList(i, Math.min(codes.size(), i + SNAPSHOT_CHUNK));
                fuyao.thsIndexSnapshot(key.get(), chunk).ifPresent(data -> {
                    for (JsonNode item : data.path("item")) {
                        String code = item.path("thscode").asText(null);
                        JsonNode pct = item.path("price_change_ratio_pct");
                        if (code != null && pct.isNumber()) {
                            changePct.put(code, pct.asDouble());
                        }
                    }
                });
            }
            // 快照缺失行剔除（无温度的板块不进热力图）；成员数/涨跌 Top 如实 null
            List<SectorView> sectors = new ArrayList<>();
            for (Map.Entry<String, String> e : names.entrySet()) {
                Double pct = changePct.get(e.getKey());
                if (pct != null) {
                    sectors.add(new SectorView(e.getValue(), e.getKey(), pct, pct, null, null, null));
                }
            }
            if (sectors.isEmpty()) {
                return degraded(tag, "板块行情快照无可用行（tag=" + tag + "）");
            }
            log.info("heatmap built: tag={} sectors={} (catalog={} dropped={})",
                    tag, sectors.size(), names.size(), names.size() - sectors.size());
            return new HeatmapView(Instant.now().toString(), false, tag, List.copyOf(sectors),
                    "MVP：板块温度=指数快照涨跌幅（等权）；member_count/top_gainer/top_loser"
                            + " 如实缺省——成分下钻待后续");
        } catch (RuntimeException e) {
            log.warn("heatmap degraded: upstream failure tag={}", tag, e);
            return degraded(tag, "上游调用失败：" + e.getMessage() + "——降级空态");
        }
    }

    private static HeatmapView degraded(String tag, String note) {
        return new HeatmapView(Instant.now().toString(), true, tag, List.of(), note);
    }

    private record CacheLine(HeatmapView view, long builtAt) {
    }
}
