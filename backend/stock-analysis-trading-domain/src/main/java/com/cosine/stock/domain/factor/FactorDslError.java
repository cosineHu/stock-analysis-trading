package com.cosine.stock.domain.factor;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 因子 DSL 结构化编译错误（票 M4-05，dsl.py {@code DslError} 逐字段镜像）。
 *
 * <p>错误码族 E001–E016（E012/E015 上游未使用，保留占位）：
 * E001 未知标识符 / E002 未知函数 / E003 参数数量或常量形态非法（含 clamp lo&gt;hi）/
 * E004 窗口或 q 范围 / E005 负 shift（未来函数）/ E006 AST 深度超限 / E007 token 数超限 /
 * E008 静态除零 / E009 截面算子嵌在时序窗口内 / E010 power 指数越界 /
 * E011 winsorize k 越界 / E013 运行期依赖列缺失（fail-closed）/ E014 语法错误 /
 * E016 常量表达式。可编程判别：{@code code()} 为稳定契约（前端按码渲染提示）。
 *
 * @param code    错误码（E0xx 稳定枚举语义，见类注）
 * @param message 人类可读信息（中文，与 TSP 文案同源）
 * @param offset  出错记号在公式文本中的偏移（0 = 全局性错误）
 * @param detail  结构化上下文（name/param/n 等键，按错误码而定）
 */
public record FactorDslError(String code, String message, int offset, Map<String, Object> detail) {

    public FactorDslError {
        detail = detail == null ? Map.of() : Map.copyOf(detail);
    }

    /** 便捷构造（无 detail）。 */
    public static FactorDslError of(String code, String message, int offset) {
        return new FactorDslError(code, message, offset, Map.of());
    }

    /** 便捷构造（Map 形态 detail——数字/字符串值混排）。 */
    public static FactorDslError of(String code, String message, int offset, Map<String, ?> detail) {
        Map<String, Object> copy = new LinkedHashMap<>();
        detail.forEach(copy::put);
        return new FactorDslError(code, message, offset, copy);
    }

    /** TSP {@code DslError.to_dict()} 兼容形状（validate 响应 errors[] 条目）。 */
    public Map<String, Object> toPayload() {
        Map<String, Object> position = new LinkedHashMap<>();
        position.put("offset", offset);
        position.put("line", 1);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("position", position);
        body.put("detail", detail);
        return body;
    }
}
