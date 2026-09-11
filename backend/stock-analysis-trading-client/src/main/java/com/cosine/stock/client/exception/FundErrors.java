package com.cosine.stock.client.exception;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.util.SafeEcho;

/**
 * fund 基金查询域错误码（§10.11 基金 MVP；与 {@link MonitorErrors} 同风格）。
 *
 * <p>本域全部为「查询参数非法」语义 → 一律 400（{@link ErrorHttpStatus} 缺省
 * 分支，无需按码登记）；上游侧错误（3001 未找到/3002 未就绪/3004 不支持）不进
 * 本类——按 heatmap 模式在 exe 层降级为 degraded=true + note，不抛 5xx。
 */
public final class FundErrors {

    /** 缺省码：查询参数非法（code 缺失/格式非法、days 越界、type 枚举外）。 */
    public static final String PARAM_INVALID = "FUND-001";

    private FundErrors() {
    }

    /** 基金代码缺失/非法（须 6 位数字，可带 .SH/.SZ/.BJ/.OF 后缀）。 */
    public static BizException codeInvalid(String raw) {
        return new BizException(PARAM_INVALID,
                "基金代码非法（须 6 位数字，可选后缀 .SH/.SZ/.BJ/.OF）: " + safe(raw));
    }

    /** 基金代码缺失。 */
    public static BizException codeRequired() {
        return new BizException(PARAM_INVALID, "code 不能为空");
    }

    /** fund type 枚举外（合法值 otc/exchange/reits）。 */
    public static BizException typeInvalid(String raw) {
        return new BizException(PARAM_INVALID,
                "type 必须为 otc|exchange|reits 之一: " + safe(raw));
    }

    /** 净值区间 days 非法（非整数/越界——护栏 1..1826 天，约 5 年上限）。 */
    public static BizException daysInvalid(String raw, int minDays, int maxDays) {
        return new BizException(PARAM_INVALID,
                "days 必须为 " + minDays + ".." + maxDays + " 的整数: " + safe(raw));
    }

    /** 裸 6 位代码无法推导市场后缀（exchange 域仅 5xxxxx→.SH / 1xxxxx→.SZ）。 */
    public static BizException suffixUnresolvable(String raw) {
        return new BizException(PARAM_INVALID,
                "无法从裸代码推导市场后缀（5 开头→.SH / 1 开头→.SZ；场外基金请传 type=otc 或完整 .OF 代码）: " + safe(raw));
    }

    private static String safe(String raw) {
        return SafeEcho.sanitize(raw);
    }
}
