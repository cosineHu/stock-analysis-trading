package com.cosine.stock.app.market.executor;

import com.cosine.stock.infrastructure.storage.market.ExtDataStore;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/**
 * ext-data 维度成分映射（RPS-501/SECTOR-501 共用；上游
 * market_overview_builder {@code _dimension_field} + rps_rotation
 * {@code _load_concept_map_df} 的收窄对偶）。
 *
 * <p>扫描全部 ext-data 配置：字段 name/label 含候选词（概念/concept/theme =
 * concept；行业/industry/sector = industry）的列即维度列；成员标签按
 * {@link RpsRotationExe#DIM_SEPARATORS} 分隔边界拆分（无连字符——行业路径
 * 靠 "-" 分层）。symbol 大写对齐。
 *
 * <p>维度成分是 snapshot（进程内不变）→ 按 kind 缓存 600s（上游同 TTL）；
 * ext-data 配置增删后至多 10 分钟生效（配置变更属低频操作）。
 */
@Component
public class DimensionMapExe {

    record Cached(Map<String, Set<String>> memberBySymbol, int memberCount) {
    }

    private final ExtDataStore store;
    private final ConcurrentHashMap<String, Cached> cache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> cacheTs = new ConcurrentHashMap<>();

    public DimensionMapExe(ExtDataStore store) {
        this.store = store;
    }

    /**
     * 装载维度映射（大写 symbol → 成员集合）。
     *
     * @param kind concept / industry
     * @return null=无任何维度数据（诚实空形交调用方）
     */
    public Map<String, Set<String>> load(String kind) {
        long now = System.currentTimeMillis();
        Cached cached = cache.get(kind);
        Long ts = cacheTs.get(kind);
        if (cached != null && ts != null && now - ts < 600_000L) {
            return cached.memberBySymbol().isEmpty() ? null : cached.memberBySymbol();
        }
        List<String> needles = RpsRotationExe.DIM_NEEDLES.get(kind);
        if (needles == null) {
            return null;
        }
        Map<String, Set<String>> memberBySymbol = new LinkedHashMap<>();
        Set<String> members = new LinkedHashSet<>();
        for (ExtDataStore.ExtConfigData config : store.list()) {
            String field = dimensionField(config, needles);
            if (field == null) {
                continue;
            }
            for (Map<String, Object> row : store.readRows(config.id(), config.mode(), null)) {
                Object dim = row.get(field);
                if (dim == null) {
                    continue;
                }
                Object symbol = row.get("symbol");
                if (symbol == null) {
                    continue;
                }
                for (String m : RpsRotationExe.splitMembers(String.valueOf(dim))) {
                    // 上游 _symbol_keys 口径：全代码与裸代码两键都登记（分钟K/daily
                    // 面按裸 6 位对齐，ext-data 行多为全代码）
                    String up = String.valueOf(symbol).trim().toUpperCase();
                    memberBySymbol.computeIfAbsent(up,
                            k -> new LinkedHashSet<>()).add(m);
                    if (up.contains(".")) {
                        memberBySymbol.computeIfAbsent(up.split("\\.", 2)[0],
                                k -> new LinkedHashSet<>()).add(m);
                    }
                    members.add(m);
                }
            }
        }
        cache.put(kind, new Cached(memberBySymbol, members.size()));
        cacheTs.put(kind, now);
        return memberBySymbol.isEmpty() ? null : memberBySymbol;
    }

    /** 维度成员去重总数（缓存命中面）。 */
    public int memberCount(String kind) {
        load(kind);
        Cached cached = cache.get(kind);
        return cached == null ? 0 : cached.memberCount();
    }

    /** 上游 _dimension_field 口径：fields[].name/label 含候选词（大小写不敏感）。 */
    private String dimensionField(ExtDataStore.ExtConfigData config, List<String> needles) {
        var fields = config.raw().path("fields");
        if (!fields.isArray()) {
            return null;
        }
        for (var field : fields) {
            String name = field.path("name").asText("");
            String label = field.path("label").asText("");
            String haystack = (name + " " + label).toLowerCase();
            for (String needle : needles) {
                if (haystack.contains(needle.toLowerCase())) {
                    return name;
                }
            }
        }
        return null;
    }
}
