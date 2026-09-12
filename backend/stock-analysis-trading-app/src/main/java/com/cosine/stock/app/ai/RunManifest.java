package com.cosine.stock.app.ai;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.TreeMap;

/**
 * 方法学指纹（吸收矩阵 2026-09-13，VT governance/manifest.py 移植）：
 * 对「哪套提示词/哪个模型算出了这份结论」给出可 diff 的哈希——
 * canonical 串 = 模型标识 + 按 key 排序的 (资产名 = sha256(资产文本)) 逐行拼接；
 * 时间戳不入哈希（VT 原则：同方法学必同指纹，跨报告 diff 才有意义）。
 *
 * <p>消费方：AI 日报 {@code Provenance.methodologyHash}（§10.7 披露面第六字段，
 * 可空兼容旧报告）；提示词资产变更（DSA 资产修订/口径调整）即指纹变化，报告页/审计
 * 侧据此判断两份结论是否同方法学产出。哈希输入不含用户数据/行情内容——指纹标识
 * 「方法学」，非「单次运行」。
 */
public final class RunManifest {

    private RunManifest() {
    }

    /**
     * @param model        模型标识（如 deepseek-flash；null/空以 "unknown" 入串）
     * @param namedPrompts 方法学家产清单（名称 → 全文），如四专家+decision 的 sysPrompt
     * @return 64 位十六进制 sha256 指纹
     */
    public static String methodologyHash(String model, Map<String, String> namedPrompts) {
        StringBuilder canonical = new StringBuilder();
        canonical.append("model=").append(model == null || model.isBlank() ? "unknown" : model)
                .append('\n');
        for (Map.Entry<String, String> e : new TreeMap<>(namedPrompts).entrySet()) {
            canonical.append(e.getKey()).append('=')
                    .append(sha256Hex(e.getValue() == null ? "" : e.getValue()))
                    .append('\n');
        }
        return sha256Hex(canonical.toString());
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16))
                        .append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("sha-256 unavailable", e);
        }
    }
}
