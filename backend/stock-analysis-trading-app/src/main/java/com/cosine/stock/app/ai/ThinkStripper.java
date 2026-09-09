package com.cosine.stock.app.ai;

/**
 * AgentScope 出口统一剥离 {@code <think>…</think>}（票 M5-01 ②；spec Q5：
 * think 不进报告、不留日志）。纯静态函数：无日志器、无副作用、无内容外泄面。
 *
 * <p>语义（贪婪/非贪婪取舍以此为准，测试钉住）：
 * <ul>
 *   <li>无 think：原文仅首尾裁剪返回；</li>
 *   <li>单块/跨行/多段：逐块删除，块间正文保留（非贪婪，不跨块吞并）；</li>
 *   <li>嵌套：按「最外层整体删除」——深度计数找到与首个 {@code <think>} 匹配的
 *       最外层 {@code </think>}，内外层内容一并删除（朴素非贪婪会残留游离
 *       {@code </think>}，朴素贪婪会跨块吞并正文，均不采用）；</li>
 *   <li>未闭合（截断生成）：自 {@code <think>} 起吞到文本尾（fail-closed 防泄漏）；</li>
 *   <li>游离 {@code </think>}（无配对开标签的退化输出）：一律删除。</li>
 * </ul>
 */
public final class ThinkStripper {

    private static final String OPEN = "<think>";
    private static final String CLOSE = "</think>";

    private ThinkStripper() {
    }

    /** 剥离全部 think 块并首尾裁剪；null 安全（null 与空白归一为空串）。 */
    public static String strip(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(text.length());
        int cursor = 0;
        while (cursor <= text.length()) {
            int open = text.indexOf(OPEN, cursor);
            if (open < 0) {
                out.append(text, cursor, text.length());
                break;
            }
            out.append(text, cursor, open);
            cursor = skipThinkBlock(text, open);
            if (cursor >= text.length()) {
                break;
            }
        }
        // 游离闭标签（无开标签配对）同样视为 think 痕迹，出口零残留
        String cleaned = out.toString().replace(CLOSE, "");
        return cleaned.trim();
    }

    /** 返回首个 think 块（含嵌套，最外层整体）结束后的下标；未闭合则返回文本长度。 */
    private static int skipThinkBlock(String text, int openIndex) {
        int depth = 1;
        int i = openIndex + OPEN.length();
        while (i < text.length()) {
            int nextOpen = text.indexOf(OPEN, i);
            int nextClose = text.indexOf(CLOSE, i);
            if (nextClose < 0) {
                return text.length();   // 未闭合：吞到尾（截断生成防泄漏）
            }
            if (nextOpen >= 0 && nextOpen < nextClose) {
                depth++;
                i = nextOpen + OPEN.length();
            } else {
                depth--;
                i = nextClose + CLOSE.length();
                if (depth == 0) {
                    return i;
                }
            }
        }
        return text.length();
    }
}
