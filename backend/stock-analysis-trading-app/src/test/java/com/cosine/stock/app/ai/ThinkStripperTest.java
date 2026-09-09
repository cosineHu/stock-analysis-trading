package com.cosine.stock.app.ai;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M5-01 ②：think 剥离三态（跨行/多段/无 think）+ 嵌套最外层整体删除 +
 * 未闭合/游离闭标签 fail-closed + 不留痕断言（无日志器、出口零残留）。
 * 纯 JVM，不依赖 Spring/LLM。
 */
class ThinkStripperTest {

    // ─────────────────────────────────────────────── 三态：无 think / 跨行 / 多段

    @Test
    void noThinkTextPassesThroughTrimmed() {
        assertThat(ThinkStripper.strip("纯观点正文，无思考块。")).isEqualTo("纯观点正文，无思考块。");
        // 无 think 但首尾空白：只做首尾裁剪，正文不动
        assertThat(ThinkStripper.strip("  \n 观点 A \n\t ")).isEqualTo("观点 A");
    }

    @Test
    void stripsSingleBlockInlineAndMultiline() {
        assertThat(ThinkStripper.strip("<think>推理…</think>结论 X")).isEqualTo("结论 X");
        assertThat(ThinkStripper.strip("<think>x</think>结论 X<think>y</think>尾巴")).isEqualTo("结论 X尾巴");
        // 跨行块整体删除
        assertThat(ThinkStripper.strip("""
                <think>
                第一行推理
                第二行推理
                </think>
                最终答案 42""")).isEqualTo("最终答案 42");
    }

    @Test
    void stripsMultipleSegmentsKeepingInBetweenText() {
        // 多段：段间正文必须保留（钉住「不跨块贪婪吞并」取舍）；仅首尾裁剪，块间空行不动
        String in = "<think>A 段</think>\n正文保留。\n<think>B 段更长\n跨两行</think>\n收尾";
        assertThat(ThinkStripper.strip(in)).isEqualTo("正文保留。\n\n收尾");
    }

    // ─────────────────────────────────────────────────────── 嵌套：最外层整体删除

    @Test
    void nestedThinkRemovedAsOutermostWhole() {
        // 外层内容 a、内层 b、外层续 c 全部随最外层块删除
        assertThat(ThinkStripper.strip("<think>a<think>b</think>c</think>答案")).isEqualTo("答案");
        // 深两层嵌套
        assertThat(ThinkStripper.strip("<think>1<think>2<think>3</think>2b</think>1b</think>OK"))
                .isEqualTo("OK");
    }

    @Test
    void tradeoffPinnedNeitherGreedyNorNaiveNonGreedy() {
        // 贪婪取舍面 1：若用贪婪 DOTALL 正则，两个独立段之间的正文会被吞并——本实现保留
        assertThat(ThinkStripper.strip("<think>one</think>KEEP<think>two</think>"))
                .isEqualTo("KEEP");
        // 贪婪取舍面 2：朴素非贪婪会在嵌套场景残留游离 </think>——本实现零残留
        String nested = "<think>a<think>b</think>c</think>答案";
        String out = ThinkStripper.strip(nested);
        assertThat(out).isEqualTo("答案");
        assertThat(out).doesNotContain("<think>").doesNotContain("</think>");
    }

    // ─────────────────────────────────────────────────── 截断/退化：fail-closed

    @Test
    void unclosedThinkSwallowedToEnd() {
        // 截断生成：开了没关——自 <think> 起全部删除
        assertThat(ThinkStripper.strip("结论开头<think>半截推理没有闭合")).isEqualTo("结论开头");
        assertThat(ThinkStripper.strip("<think>从头就在推理")).isEqualTo("");
    }

    @Test
    void strayClosingTagRemoved() {
        // 游离闭标签（无开标签）只删标签本身，前后正文保留
        assertThat(ThinkStripper.strip("残缺</think>正常结论")).isEqualTo("残缺正常结论");
    }

    // ─────────────────────────────────────────────────────────── null 安全 + 不留痕

    @Test
    void nullAndEmptyNormalizeToEmpty() {
        assertThat(ThinkStripper.strip(null)).isEmpty();
        assertThat(ThinkStripper.strip("")).isEmpty();
        assertThat(ThinkStripper.strip("   ")).isEmpty();
        assertThat(ThinkStripper.strip("<think></think>")).isEmpty();
    }

    @Test
    void exitLeavesNoThinkTraceAndNoLogger() throws Exception {
        List<String> samples = List.of(
                "<think>r</think>正文",
                "<think>1<think>2</think>3</think>答案",
                "<think>未闭合",
                "游离</think>正文",
                "<think>A</think>中<think>B</think>尾");
        for (String sample : samples) {
            assertThat(ThinkStripper.strip(sample))
                    .doesNotContain("<think>")
                    .doesNotContain("</think>");
        }
        // spec Q5「不留日志」：剥离器不声明任何日志器字段
        for (Field field : ThinkStripper.class.getDeclaredFields()) {
            assertThat(field.getType().getName()).doesNotStartWith("org.slf4j");
        }
    }
}
