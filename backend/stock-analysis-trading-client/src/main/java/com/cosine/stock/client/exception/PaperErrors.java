package com.cosine.stock.client.exception;

/**
 * 模拟盘（Paper Trading）域错误码（.scratch/paper/spec.md 票01；与
 * {@link GuardianErrors} 同风格）。
 *
 * <p>HTTP 映射（状态归属见 {@link ErrorHttpStatus} 注册表）：PARAM_INVALID /
 * STATE_CONFLICT / EXEC_UNSUPPORTED 均不登记 → 400 缺省分支（上游
 * api/paper.py 对账户冻结/撤单 miss/参数非法统一 400，逐条对齐）；ACCOUNT_NOT_FOUND
 * / RULE_NOT_FOUND → <b>404</b>（按 id 定位空集——上游 api/paper.py
 * delete_account/auto_rules miss 的 404 同语义）。EXEC_UNSUPPORTED 是执行通道
 * 扩展（custom/paper-execution/*）的具名拒绝——本仓无策略信号 tick 执行器/
 * 冻结快照指纹/实时风控（spec 偏差登记第 1 条），替代路径 = paper 自动
 * 规则或回测。
 */
public final class PaperErrors {

    /** 请求参数/状态非法（账户 id 形态、qty 非 100 倍数、qty/amount 双给或双缺、费用越界、撤单 miss 等）。 */
    public static final String PARAM_INVALID = "PAPER-001";
    /** 账户不存在（DELETE /account 按 ?account= 定位空集）。 */
    public static final String ACCOUNT_NOT_FOUND = "PAPER-NF";
    /** 自动规则不存在（enabled/delete 按 id 定位空集）。 */
    public static final String RULE_NOT_FOUND = "PAPER-NF-RULE";
    /** 冻结账户拒单（上游同 400，不登记 409——HTTP 语义对齐上游 api/paper.py）。 */
    public static final String STATE_CONFLICT = "PAPER-CONFLICT";
    /** 执行通道扩展具名拒绝（策略信号 tick 执行器/冻结快照/实时风控未建）。 */
    public static final String EXEC_UNSUPPORTED = "PAPER-EXEC-501";

    private PaperErrors() {
    }
}
