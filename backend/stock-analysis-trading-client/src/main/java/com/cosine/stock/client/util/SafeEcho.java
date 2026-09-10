package com.cosine.stock.client.util;

/**
 * 错误回显净化单点（票：架构评审候选 1 归一）：白名单字符过滤 + 64 截断，
 * 防注入/防泄露/防超长放大（票03 口径）。此前同实现散落 client 9 个 Errors 类、
 * app mining/ai 域与 exporter 共 12+ 处，均为本方法的委托或拷贝——政策改动
 * （白名单/截断长度）只改这里。
 *
 * <p><b>已登记例外（有意不经本方法）</b>：
 * <ul>
 *   <li>{@code ReportScheduler.assertCompleteProvenance} 的 missingFields 消息
 *       ——域内固定中文词表，白名单会剥除中文使消息失义；</li>
 *   <li>{@code ChannelType.safe}（domain/notify）——白名单含 {@code @:_-} 且
 *       无截断，是「渠道枚举回显」语义而非错误回显净化；</li>
 *   <li>{@code ExpertInputPack}/{@code LiveInputPackSource} 的 safe——「（缺失）」
 *       占位语义，非净化。</li>
 * </ul>
 */
public final class SafeEcho {

    private SafeEcho() {
    }

    public static String sanitize(String raw) {
        if (raw == null) {
            return "null";
        }
        String filtered = raw.replaceAll("[^a-zA-Z0-9._\\-]", "");
        return filtered.length() <= 64 ? filtered : filtered.substring(0, 64);
    }
}
