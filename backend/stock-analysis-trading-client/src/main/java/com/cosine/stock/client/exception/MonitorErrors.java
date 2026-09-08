package com.cosine.stock.client.exception;

import com.alibaba.cola.exception.BizException;

/**
 * monitor 监控规则域错误码（票 M3-03；与 {@link WatchlistErrors} 同风格）。
 *
 * <p>TSP monitor_rules.validate() 的 ValueError 与 API 层 HTTPException(400)
 * 一律映射 400（GlobalExceptionHandler 缺省分支，无需按码登记）；
 * 「路径定位规则不存在」本票契约定为 <b>400</b>（api-contract §2.7
 * DELETE 未知 id → 400，偏离 TSP 404，工单明示）。
 */
public final class MonitorErrors {

    /** 规则 id 非法（不在 TSP ID_RE ^[a-z0-9_]{1,40}$ 内）。 */
    public static final String ID_INVALID = "MONITOR-001";
    /** 规则 name 缺失/空白。 */
    public static final String NAME_INVALID = "MONITOR-002";
    /** type 不在 9 种之内。 */
    public static final String TYPE_INVALID = "MONITOR-003";
    /** scope 不在 4 种之内 / scope 组合约束不满足（symbols 空集、group_id 缺失等）。 */
    public static final String SCOPE_INVALID = "MONITOR-004";
    /** direction/severity/logic/asset_type 枚举非法。 */
    public static final String ENUM_INVALID = "MONITOR-005";
    /** conditions 非法（空条件树/超量/缺 field 或 op/op 越出 7 种/字段不在白名单/value 缺失）。 */
    public static final String CONDITION_INVALID = "MONITOR-006";
    /** cooldown_seconds 非法（负数/非整数）。 */
    public static final String COOLDOWN_INVALID = "MONITOR-007";
    /** type 专属字段非法（strategy_id 缺失或未知、ladder metric/threshold、sector targets、date remind_date 等）。 */
    public static final String RULE_TYPE_FIELD_INVALID = "MONITOR-008";
    /** 该用户规则数已达配置上限（app.monitor.max-rules-per-user）。 */
    public static final String RULE_LIMIT_EXCEEDED = "MONITOR-009";
    /** 路径定位的规则不存在（含跨用户 id 不可见——按工单契约回 400）。 */
    public static final String RULE_NOT_FOUND = "MONITOR-010";
    /** 规则序列化体积超护栏（单条 ≤ 64KB，防超大 jsonb 存储与响应放大）。 */
    public static final String RULE_TOO_LARGE = "MONITOR-011";
    /** dev 端点（test/trigger-ladder）求值数据面缺失/不适用（TSP HTTPException 400 同语义）。 */
    public static final String DEV_EVAL_UNAVAILABLE = "MONITOR-012";
    /** abnormal 查询参数越界（TSP FastAPI Query ge/le 校验 → 422；本仓统一 400）。 */
    public static final String ABNORMAL_PARAM_INVALID = "MONITOR-013";
    /** 批次托管规则（lot 派生命名空间且批次存活）不可经监控中心改删（票 M3-08 承接票03 审查遗留；TSP 409 同语义）。 */
    public static final String LOT_CUSTODY = "MONITOR-014";

    private MonitorErrors() {
    }

    public static BizException idInvalid(String raw) {
        return new BizException(ID_INVALID, "规则 id 非法 (仅小写字母数字下划线, 1-40字符): " + safe(raw));
    }

    public static BizException nameInvalid() {
        return new BizException(NAME_INVALID, "规则 name 不能为空");
    }

    /** 文本字段超长度护栏（name/message/webhook_url 等，票01 note 同款廉价护栏）。 */
    public static BizException textTooLong(String field, int max) {
        return new BizException(NAME_INVALID, field + " 超长 (上限 " + max + " 字符)");
    }

    /** 字段必须为字符串（TSP pydantic str 同约束；防 String.valueOf 静默强转）。 */
    public static BizException mustBeString(String field) {
        return new BizException(NAME_INVALID, field + " 必须是字符串");
    }

    /** 字段必须为数字（score_min/score_max 等曾静默放行的类型口收口）。 */
    public static BizException mustBeNumber(String field) {
        return new BizException(RULE_TYPE_FIELD_INVALID, field + " 必须是数字");
    }

    /** 字段必须为对象（basic_filter 非 Map 曾被静默忽略）。 */
    public static BizException mustBeObject(String field) {
        return new BizException(RULE_TYPE_FIELD_INVALID, field + " 必须是对象");
    }

    /** enabled 必须为布尔（非布尔曾静默落 false 且 jsonb 保留原值，读写回显不一致）。 */
    public static BizException enabledInvalid(Object raw) {
        return new BizException(ENUM_INVALID, "enabled 必须是布尔值: " + safe(String.valueOf(raw)));
    }

    /** symbols 元素类型非法（嵌套对象/数字经 String.valueOf 曾放行入库）。 */
    public static BizException symbolEntryInvalid() {
        return new BizException(SCOPE_INVALID, "symbols 必须是字符串数组");
    }

    public static BizException symbolsTooMany(int count) {
        return new BizException(SCOPE_INVALID, "symbols 数量超上限: " + count);
    }

    /** asset_type 组合约束（TSP 同语义）：index 限 signal/price + symbols 作用域等。 */
    public static BizException assetTypeCombinationInvalid(String reason) {
        return new BizException(ENUM_INVALID, reason);
    }

    /** webhook_url 非法（非空时须 http(s) 且限长；推送接线票前先拦明显垃圾）。 */
    public static BizException webhookUrlInvalid() {
        return new BizException(RULE_TYPE_FIELD_INVALID, "webhook_url 必须是 http(s) 开头的合法地址");
    }

    public static BizException ruleTooLarge(int maxBytes) {
        return new BizException(RULE_TOO_LARGE, "规则体积超上限 (" + maxBytes + " 字节)");
    }

    public static BizException typeInvalid(Object type) {
        return new BizException(TYPE_INVALID, "type 必须是 " + RuleVocabulary.RULE_TYPES + " 之一: " + safe(String.valueOf(type)));
    }

    public static BizException scopeInvalid(Object scope) {
        return new BizException(SCOPE_INVALID, "scope 必须是 " + RuleVocabulary.SCOPES + " 之一: " + safe(String.valueOf(scope)));
    }

    public static BizException symbolsRequired() {
        return new BizException(SCOPE_INVALID, "scope=symbols 时 symbols 不能为空");
    }

    public static BizException groupRequired() {
        return new BizException(SCOPE_INVALID, "scope=watchlist_group 时必须选择自选分组");
    }

    public static BizException groupUnknown(String groupId) {
        return new BizException(SCOPE_INVALID, "自选分组不存在或已被删除, 请重新选择: " + safe(groupId));
    }

    /** 分时穿越信号依赖逐标的订阅（TSP：分时穿越信号仅支持指定标的）。 */
    public static BizException intradaySymbolsOnly() {
        return new BizException(SCOPE_INVALID, "分时穿越信号仅支持 scope=symbols");
    }

    public static BizException directionInvalid(Object direction) {
        return new BizException(ENUM_INVALID, "direction 必须是 " + RuleVocabulary.DIRECTIONS + " 之一: " + safe(String.valueOf(direction)));
    }

    public static BizException severityInvalid(Object severity) {
        return new BizException(ENUM_INVALID, "severity 必须是 " + RuleVocabulary.SEVERITIES + " 之一: " + safe(String.valueOf(severity)));
    }

    public static BizException logicInvalid(Object logic) {
        return new BizException(ENUM_INVALID, "logic 必须是 " + RuleVocabulary.LOGICS + " 之一: " + safe(String.valueOf(logic)));
    }

    public static BizException assetTypeInvalid(Object assetType) {
        return new BizException(ENUM_INVALID, "asset_type 必须是 [stock, etf, index] 之一: " + safe(String.valueOf(assetType)));
    }

    public static BizException notifyEventInvalid(Object event) {
        return new BizException(ENUM_INVALID, "notify_events 包含非法事件: " + safe(String.valueOf(event)));
    }

    public static BizException conditionsEmpty() {
        return new BizException(CONDITION_INVALID, "conditions 不能为空");
    }

    public static BizException conditionsTooMany(int count) {
        return new BizException(CONDITION_INVALID, "conditions 最多 " + RuleVocabulary.MAX_CONDITIONS + " 条: " + count);
    }

    public static BizException conditionMalformed(int index, String reason) {
        return new BizException(CONDITION_INVALID, "第 " + (index + 1) + " 个条件: " + reason);
    }

    public static BizException cooldownInvalid(Object raw) {
        return new BizException(COOLDOWN_INVALID, "cooldown_seconds 必须是非负整数: " + safe(String.valueOf(raw)));
    }

    public static BizException strategyIdRequired() {
        return new BizException(RULE_TYPE_FIELD_INVALID, "策略类型规则必须指定 strategy_id");
    }

    public static BizException strategyFieldInvalid(String reason) {
        return new BizException(RULE_TYPE_FIELD_INVALID, reason);
    }

    public static BizException strategyUnknown(String strategyId) {
        return new BizException(RULE_TYPE_FIELD_INVALID, "策略不存在: " + safe(strategyId));
    }

    public static BizException scoreRangeInvalid(String reason) {
        return new BizException(RULE_TYPE_FIELD_INVALID, "评分区间非法: " + reason);
    }

    public static BizException ladderFieldInvalid(String reason) {
        return new BizException(RULE_TYPE_FIELD_INVALID, reason);
    }

    public static BizException sectorFieldInvalid(String reason) {
        return new BizException(RULE_TYPE_FIELD_INVALID, reason);
    }

    public static BizException abnormalFieldInvalid(String reason) {
        return new BizException(RULE_TYPE_FIELD_INVALID, reason);
    }

    public static BizException volumeDeltaFieldInvalid(String reason) {
        return new BizException(RULE_TYPE_FIELD_INVALID, reason);
    }

    public static BizException dateFieldInvalid(String reason) {
        return new BizException(RULE_TYPE_FIELD_INVALID, reason);
    }

    public static BizException limitExceeded(int max) {
        return new BizException(RULE_LIMIT_EXCEEDED, "监控规则数已达上限 (" + max + "), 请先删除或停用部分规则");
    }

    /** 路径定位的规则不存在（DELETE/按 id 写；本票契约 400，偏离 TSP 404）。 */
    public static BizException ruleNotFound(String ruleId) {
        return new BizException(RULE_NOT_FOUND, "规则不存在: " + safe(ruleId));
    }

    /** abnormal 查询参数越界（TSP FastAPI Query ge/le 同语义，本仓 400）。 */
    public static BizException abnormalParamInvalid(String reason) {
        return new BizException(ABNORMAL_PARAM_INVALID, "abnormal 查询参数非法: " + safe(reason));
    }

    /**
     * 批次托管规则改删拦截（票 M3-08 承接票03 审查遗留；TSP monitor_rules.py
     * save/delete 409 同文案）——「持仓提醒」页托管的 lot 派生规则（本仓为
     * 虚拟规则 lot_{id}_p/_d，规则表内该命名空间且批次存活者同判）监控中心只读。
     */
    public static BizException lotCustodied(boolean deleting) {
        return new BizException(LOT_CUSTODY, deleting
                ? "该规则由「持仓提醒」页托管, 请在持仓提醒页删除批次"
                : "该规则由「持仓提醒」页托管, 请在持仓提醒页修改");
    }

    /** 错误信息里只允许回显受限字符并截断，防注入/防泄露/防超长放大。 */
    private static String safe(String raw) {
        if (raw == null) {
            return "null";
        }
        String filtered = raw.replaceAll("[^a-zA-Z0-9._\\-]", "");
        return filtered.length() <= 64 ? filtered : filtered.substring(0, 64);
    }

    /** 枚举词表单一来源（client 为分层最底层，domain {@code MonitorRules} 复用同一常量；
     *  不可变包装——词表同时是校验依据，禁止运行时变异）。 */
    public static final class RuleVocabulary {
        public static final java.util.SortedSet<String> RULE_TYPES = java.util.Collections
                .unmodifiableSortedSet(new java.util.TreeSet<>(java.util.List.of(
                        "strategy", "signal", "price", "market",
                        "ladder", "sector", "abnormal", "volume_delta", "date")));
        public static final java.util.SortedSet<String> SCOPES = java.util.Collections
                .unmodifiableSortedSet(new java.util.TreeSet<>(java.util.List.of(
                        "symbols", "all", "sector", "watchlist_group")));
        public static final java.util.SortedSet<String> DIRECTIONS = java.util.Collections
                .unmodifiableSortedSet(new java.util.TreeSet<>(java.util.List.of(
                        "entry", "exit", "both", "up", "down")));
        public static final java.util.SortedSet<String> SEVERITIES = java.util.Collections
                .unmodifiableSortedSet(new java.util.TreeSet<>(java.util.List.of(
                        "info", "warn", "critical")));
        public static final java.util.SortedSet<String> LOGICS = java.util.Collections
                .unmodifiableSortedSet(new java.util.TreeSet<>(java.util.List.of("and", "or")));
        public static final int MAX_CONDITIONS = 8;

        private RuleVocabulary() {
        }
    }
}
