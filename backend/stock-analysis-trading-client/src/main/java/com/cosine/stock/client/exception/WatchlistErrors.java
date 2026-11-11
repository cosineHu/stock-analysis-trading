package com.cosine.stock.client.exception;

import com.cosine.stock.client.util.SafeEcho;
import com.alibaba.cola.exception.BizException;

/**
 * watchlist 自选域错误码（票 M3-01；与 NotifyErrors 同风格）。
 *
 * <p>TSP KeyError（标的/分组不存在于<b>路径定位</b>操作）→ 404 语义由
 * {@link #SYMBOL_NOT_FOUND}/{@link #GROUP_NOT_FOUND} 承载
 * （状态归属见 {@link ErrorHttpStatus} 注册表）；其余校验类一律 400（TSP ValueError）。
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

    /**
     * 批量分组转移的校验类拒绝（上游 ValueError → 400）。
     *
     * <p>消息为固定文案、不含用户输入——上游各分支均是「来源/目标/选择不自洽」的
     * 状态说明（如「请选择其他目标分组」「所选标的已不在自选中，请刷新后重试」）。
     * 错误码复用 {@link #GROUP_UNKNOWN} 族：语义归属「分组操作被拒」。
     */
    public static BizException transferRejected(String message) {
        return new BizException(GROUP_UNKNOWN, message);
    }

    /** 错误回显净化（票03 口径；架构评审候选 1 归一——单点 SafeEcho.sanitize）。 */
    private static String safe(String raw) {
        return SafeEcho.sanitize(raw);
    }
}
