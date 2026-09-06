package com.cosine.stock.client.dto;

import java.time.Instant;

/**
 * 全局凭证池条目视图（票18，管理员只读）：仅元数据 —— 密文列（ciphertext/iv/auth_tag）
 * 绝不回传，解密只发生在全局管道取 key 的瞬间。
 */
public record PoolEntryVO(Long id,
                          String provider,
                          String label,
                          Integer keyVersion,
                          Long donatedBy,
                          boolean enabled,
                          boolean hasKey,
                          Instant createdAt) {
}
