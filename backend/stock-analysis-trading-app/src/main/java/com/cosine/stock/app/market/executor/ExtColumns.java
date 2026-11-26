package com.cosine.stock.app.market.executor;

import com.cosine.stock.infrastructure.storage.market.ExtDataStore;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * ext_ 评估列命名层（M140，上游 {@code ext_factors.ext_column_name} 直移）：
 * 扩展表字段进入评估面（选股条件 DSL / 自定义信号 / overlay 条件）的<b>唯一</b>
 * 列名合成与反查点。
 *
 * <p>两个命名空间（上游同形，不混用）：
 * <ul>
 *   <li><b>评估列名</b> {@code ext_{config_id}_{field}}：消毒 {@code \W → _}
 *       （{@link Pattern#UNICODE_CHARACTER_CLASS} 口径——Python {@code \w} 是
 *       Unicode 语义，中文字段名原样保留；Java {@code \w} 缺省 ASCII，不加
 *       flag 会把中文整段换成下划线，那是静默漂移）。选股条件 / 信号白名单 /
 *       overlay 条件都引用这一形态。</li>
 *   <li><b>显示投影键</b> {@code {config_id}__{field}}（双下划线）：spec
 *       {@code id.field} → 行键（上游 {@code parse_ext_columns} 输出形态），
 *       原始字段名不做消毒（显示面不参与比较语义）。</li>
 * </ul>
 *
 * <p>反查无注册表面（上游有 factor registry，Java 无）——直接扫 config 目录 ×
 * 声明字段匹配合成名：扩展表量级 = 用户自建表数（个位数），全扫成本可忽略。
 * <b>只认时序配置</b>：snapshot 表不进评估面（回看历史注入即未来函数，上游
 * {@code numeric_timeseries_ext_columns} 同纪律）；指向 snapshot 表的 ext_ 列
 * 落 {@code unknown}（响亮失败，不静默当 NaN——静默等于悄悄放宽条件）。
 * 消毒撞名（{@code a_b}+{@code c} 与 {@code a}+{@code b_c} 同合成
 * {@code ext_a_b_c}）按配置目录序取首个，上游 registry 同形歧义。
 */
public final class ExtColumns {

    /** 评估列前缀。 */
    public static final String PREFIX = "ext_";

    /** 消毒：非 [字母数字_] → _，Unicode 口径（中文字段名保留）。 */
    private static final Pattern NON_WORD =
            Pattern.compile("\\W", Pattern.UNICODE_CHARACTER_CLASS);

    private ExtColumns() {
    }

    /** true = ext_ 前缀评估列形态（可能仍指向未知表——resolve 才裁决）。 */
    public static boolean isExtColumn(String column) {
        return column != null && column.startsWith(PREFIX);
    }

    /** 评估列名合成：{@code ext_ + 消毒(id) + _ + 消毒(field)}（上游 ext_column_name）。 */
    public static String columnName(String configId, String field) {
        return PREFIX + sanitize(configId) + "_" + sanitize(field);
    }

    /** 显示投影键：{@code {config_id}__{field}}（原始字段名，上游 parse_ext_columns 输出）。 */
    public static String displayKey(String configId, String field) {
        return configId + "__" + field;
    }

    private static String sanitize(String raw) {
        return NON_WORD.matcher(raw).replaceAll("_");
    }

    /** 显示投影 spec：{@code id.field[@HH:MM[:SS]]}。 */
    public record DisplaySpec(String configId, String field, String at) {
    }

    /**
     * 显示 spec 解析（{@code id.field[@时间]}）：时间后缀属盘中多快照折叠形态，
     * 本站截面对象为日频分区——携带即抛（诚实边界，登记偏差：不静默忽略时间，
     * 用户以为拿到的是「那个时点」的值，实际给的是整分区合并值，错误更贵）。
     */
    public static DisplaySpec parseDisplaySpec(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("空 ext_columns 投影 spec");
        }
        String text = raw.trim();
        int at = text.indexOf('@');
        if (at >= 0) {
            throw new IllegalArgumentException(
                    "ext_columns 投影不支持盘中时点 spec（" + raw + "）：本站扩展面为日频分区");
        }
        int dot = text.indexOf('.');
        if (dot <= 0 || dot == text.length() - 1) {
            throw new IllegalArgumentException("ext_columns 投影 spec 须为 id.field 形态: " + raw);
        }
        return new DisplaySpec(text.substring(0, dot), text.substring(dot + 1), null);
    }

    /** 反查目标：评估列 → (config_id, field)。 */
    public record Target(String configId, String field) {
    }

    /**
     * 反查结果：known（保序）+ unknown（ext_ 形态但无表可依——响亮失败面）。
     *
     * <p>命名不用 {@code Resolved}：那是控制面 {@code SettingResolveQryExe.Resolved} 的
     * 简单名，契约驼峰守卫按简单名索引 record 依赖（跨模块同名是常态），同名的本类
     * 会被当作控制器返回面可达而误报 {@code Target#configId}（M147 实测）。
     */
    public record Resolution(Map<String, Target> known, List<String> unknown) {

        /** 引用列里是否存在 ext_ 形态（含 unknown——调用方先裁决 unknown 再用）。 */
        public boolean hasExtReferences() {
            return !known.isEmpty() || !unknown.isEmpty();
        }
    }

    /**
     * 反查一批列名中的 ext_ 评估列（非 ext_ 前缀的列不进结果——bar/估值列由
     * 各自通道处理）。只匹配<b>时序</b>配置的声明字段；snapshot 表与未声明字段
     * 一律落 unknown。
     */
    public static Resolution resolve(Collection<String> columns, ExtDataStore store) {
        Map<String, Target> known = new LinkedHashMap<>();
        List<String> unknown = new ArrayList<>();
        if (columns == null || columns.isEmpty()) {
            return new Resolution(known, unknown);
        }
        List<ExtDataStore.ExtConfigData> configs = store.list();
        for (String column : new LinkedHashSet<>(columns)) {
            if (!isExtColumn(column)) {
                continue;
            }
            Target hit = null;
            for (ExtDataStore.ExtConfigData config : configs) {
                if (!"timeseries".equals(config.mode())) {
                    continue;
                }
                for (String field : declaredFields(config)) {
                    if (columnName(config.id(), field).equals(column)) {
                        hit = new Target(config.id(), field);
                        break;
                    }
                }
                if (hit != null) {
                    break;
                }
            }
            if (hit != null) {
                known.put(column, hit);
            } else {
                unknown.add(column);
            }
        }
        return new Resolution(known, unknown);
    }

    /** 配置声明的字段名（fields[].name；未声明 → 空表 = 无可评估列）。 */
    public static List<String> declaredFields(ExtDataStore.ExtConfigData config) {
        List<String> out = new ArrayList<>();
        var fields = config.raw().path("fields");
        if (fields.isArray()) {
            for (var f : fields) {
                String name = f.path("name").asText("");
                if (!name.isBlank()) {
                    out.add(name);
                }
            }
        }
        return out;
    }
}
