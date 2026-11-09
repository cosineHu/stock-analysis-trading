package com.cosine.stock.domain.factor;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 自定义/复合因子定义记录（票 M4-06，store.py definition dict 的强类型镜像）。
 *
 * @param id          存储主键（服务端生成；0 = 未持久化）
 * @param userId      属主（全覆盖隔离；注册表运行期 id 前缀成分）
 * @param kind        custom | composite
 * @param factorId    用户面因子 id（uf_* / cf_* slug；注册表 id = {@link
 *                    CustomFactorSpecs#registryId} 合成）
 * @param label       展示名
 * @param group       展示分组
 * @param formula     custom = DSL 公式；composite = 成员加权 zscore 和渲染文本（展示面）
 * @param members     composite 成员权重表（{factor_id: weight}；custom 为 null）——
 *                    求值与引用检查的权威源（渲染文本 %g 丢精度，不作解析源）
 * @param description 描述
 * @param direction   high | low | none
 * @param status      生命周期（{@link FactorLifecycle#STATUSES}）
 * @param version     注册表版本（重复 id 覆盖须提升，fail-closed 门禁）
 * @param lang        公式语言（dsl | python；null 归一 dsl——python 定义在 toSpec
 *                    fail-closed 拒绝，本仓未实现 Python 求值）
 * @param createdAt   创建时间
 * @param updatedAt   更新时间
 */
public record CustomFactorRecord(
        long id,
        long userId,
        String kind,
        String factorId,
        String label,
        String group,
        String formula,
        Map<String, Double> members,
        String description,
        String direction,
        String status,
        int version,
        String lang,
        Instant createdAt,
        Instant updatedAt) {

    /** 既有 14 参形态（lang 缺省 dsl——存量定义/测试夹具兼容构造）。 */
    public CustomFactorRecord(long id, long userId, String kind, String factorId,
                              String label, String group, String formula,
                              Map<String, Double> members, String description,
                              String direction, String status, int version,
                              Instant createdAt, Instant updatedAt) {
        this(id, userId, kind, factorId, label, group, formula, members, description,
                direction, status, version, null, createdAt, updatedAt);
    }

    public static final String KIND_CUSTOM = "custom";
    public static final String KIND_COMPOSITE = "composite";

    public CustomFactorRecord {
        // 成员表保序（渲染文本/引用扫描序稳定）；防御性拷贝 + 不可变视图
        members = members == null ? null
                : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(members));
    }

    public boolean isComposite() {
        return KIND_COMPOSITE.equals(kind);
    }
}
