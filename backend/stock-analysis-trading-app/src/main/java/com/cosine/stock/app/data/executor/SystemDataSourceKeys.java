package com.cosine.stock.app.data.executor;

import java.util.Optional;

/**
 * SYSTEM 凭证池取 key 端口（票18 §9.7-C）：全局管道（轮询/盘后管道）专用。
 * 与 UserSecretProvider（用户密钥）严格分属两侧 —— 全局取数路径只经本端口
 * 取 SYSTEM 池 key，绝不触碰用户凭证；用户凭证仅用于用户触发的按需取数。
 */
public interface SystemDataSourceKeys {

    /** 池内明文 key（仅在调用瞬间解密使用，禁止缓存/输出）；无可用条目 → empty。 */
    Optional<String> plainValue(String provider);
}
