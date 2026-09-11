package com.cosine.stock.client.dto;

/**
 * Web Push 测试推送结果（票 08）：向当前用户全部已订阅设备各推一条测试消息的
 * 扇出小结。ok+failed=total；failed 内含 404/410 失效订阅（已顺手清理）。
 */
public record PushTestVO(int total, int ok, int failed) {
}
