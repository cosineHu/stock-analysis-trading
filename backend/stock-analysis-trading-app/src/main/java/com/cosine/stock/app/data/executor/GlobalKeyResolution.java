package com.cosine.stock.app.data.executor;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * 全局管道 key 解析链（票18 边界修复）：env 环境变量优先 → SYSTEM 凭证池兜底。
 * 纯静态函数（Supplier 注入便于单测）—— 全局链路<b>没有</b>用户密钥这一层：
 * 票18 起 user_secrets 不再进入全局取数路径（§9.7-C：全局管道只消费 SYSTEM 池）。
 */
public final class GlobalKeyResolution {

    private GlobalKeyResolution() {
    }

    /** env 有值（非 blank）则用 env；否则解 SYSTEM 池；两者皆无 → null（free-api 通道语义）。 */
    public static String envThenPool(String envKey, Supplier<Optional<String>> poolKey) {
        if (envKey != null && !envKey.isBlank()) {
            return envKey;
        }
        return poolKey.get().orElse(null);
    }
}
