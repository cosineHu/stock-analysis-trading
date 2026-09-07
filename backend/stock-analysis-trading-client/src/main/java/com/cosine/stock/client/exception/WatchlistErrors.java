package com.cosine.stock.client.exception;

import com.alibaba.cola.exception.BizException;

/**
 * watchlist 自选域错误码（票 M3-01；与 NotifyErrors 同风格）。
 *
 * <p>TSP KeyError（标的/分组不存在于<b>路径定位</b>操作）→ 404 语义由
 * {@link #SYMBOL_NOT_FOUND}/{@link #GROUP_NOT_FOUND} 承载
 * （GlobalExceptionHandler 按码映射）；其余校验类一律 400（TSP ValueError）。
 */
public final class WatchlistErrors {

    public static final String SYMBOL_INVALID = "WATCHLIST-001";
    public static final String GROUP_NAME_INVALID = "WATCHLIST-002";
    public static final String GROUP_COLOR_INVALID = "WATCHLIST-003";
    public static final String GROUP_NAME_TAKEN = "WATCHLIST-004";
    public static final String GROUP_REORDER_MISMATCH = "WATCHLIST-005";
    public static final String GROUP_UNKNOWN = "WATCHLIST-006";
    public static final String EXT_COLUMN_UNKNOWN = "WATCHLIST-007";
    public static final String SYMBOL_NOT_FOUND = "WATCHLIST-010";
    public static final String GROUP_NOT_FOUND = "WATCHLIST-011";

    private WatchlistErrors() {
    }

    /** symbol 不合法（无法归一为 thscode，ADR-0003 canonical 入库前置校验）。 */
    public static BizException symbolInvalid(String raw) {
        return new BizException(SYMBOL_INVALID, "自选标的代码不合法: " + safe(raw));
    }

    /** batch 请求体缺 symbols 字段（fail-closed 400，不落到 NPE 500）。 */
    public static BizException symbolsMissing() {
        return new BizException(SYMBOL_INVALID, "symbols 不能为空");
    }

    /** batch 数量超上限（自选为用户内小集合，廉价护栏）。 */
    public static BizException batchTooLarge(int size) {
        return new BizException(SYMBOL_INVALID, "批量添加数量超上限: " + size);
    }

    /** note 超上限（列表接口全量回显，防单条超长放大存储与响应）。 */
    public static BizException noteTooLong() {
        return new BizException(SYMBOL_INVALID, "备注过长");
    }

    /** 分组名不合法（空/超长，TSP 上限 24 字符）。 */
    public static BizException groupNameInvalid(String reason) {
        return new BizException(GROUP_NAME_INVALID, "自选分组名不合法: " + reason);
    }

    public static BizException groupColorInvalid(String raw) {
        return new BizException(GROUP_COLOR_INVALID, "不支持的分组颜色: " + safe(raw));
    }

    public static BizException groupNameTaken(String name) {
        return new BizException(GROUP_NAME_TAKEN, "自选分组名已存在: " + safe(name));
    }

    /** reorder 的 ordered_ids 与现有分组集不一致（TSP ValueError 同语义）。 */
    public static BizException groupReorderMismatch() {
        return new BizException(GROUP_REORDER_MISMATCH, "分组顺序与现有分组不一致");
    }

    /** 请求体引用的分组不存在（TSP _validate_group_id → ValueError → 400）。 */
    public static BizException groupUnknown(String groupId) {
        return new BizException(GROUP_UNKNOWN, "自选分组不存在: " + safe(groupId));
    }

    /** ext_columns 引用未知列（白名单守卫 fail-closed）。 */
    public static BizException extColumnUnknown(String column) {
        return new BizException(EXT_COLUMN_UNKNOWN, "未知的 ext 列: " + safe(column));
    }

    /** 路径定位的自选标的不存在（TSP KeyError → 404）。 */
    public static BizException symbolNotFound(String symbol) {
        return new BizException(SYMBOL_NOT_FOUND, "自选标的不存在: " + safe(symbol));
    }

    /** 路径定位的分组不存在（TSP KeyError → 404）。 */
    public static BizException groupNotFound(String groupId) {
        return new BizException(GROUP_NOT_FOUND, "自选分组不存在: " + safe(groupId));
    }

    /** 错误信息里只允许回显受限字符并截断，防注入/防泄露/防超长放大。 */
    private static String safe(String raw) {
        if (raw == null) {
            return "null";
        }
        String filtered = raw.replaceAll("[^a-zA-Z0-9._-]", "");
        return filtered.length() <= 64 ? filtered : filtered.substring(0, 64);
    }
}
