package com.cosine.stock.app.strategy;

import com.alibaba.cola.exception.BizException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * LLM 文本 → JSON 三级容错提取（上游 _extract_json_object 直移断言）：
 * 整段直解 / markdown 围栏 / 首个花括号平衡块（前后混入解释文字）/ 尾随垃圾
 * 裁剪 / 尾逗号修复 / 全部失败 BizException。
 */
class SignalAiExtractionTest {

    @Test
    void parsesWholeTextDirectly() {
        Object raw = SignalGenerateExe.extractJsonObject("{\"name\":\"a\",\"conditions\":[]}");
        assertThat(raw).isInstanceOf(java.util.Map.class);
    }

    @Test
    void parsesFencedMarkdownBlock() {
        String text = "好的，以下是生成的信号定义：\n```json\n{\"name\":\"a\",\"conditions\":[]}\n```\n请查收。";
        assertThat(SignalGenerateExe.extractJsonObject(text)).isInstanceOf(java.util.Map.class);
    }

    @Test
    void parsesFirstBraceBlockWithProseAround() {
        String text = "根据您的描述，定义如下：{\"name\":\"a\",\"conditions\":[]} 希望有帮助。";
        assertThat(SignalGenerateExe.extractJsonObject(text)).isInstanceOf(java.util.Map.class);
    }

    @Test
    void trimsTrailingGarbageAndCommas() {
        // 尾随垃圾（闭括号后多余文字）
        assertThat(SignalGenerateExe.extractJsonObject("{\"name\":\"a\",\"conditions\":[]} 备注"))
                .isInstanceOf(java.util.Map.class);
        // 尾逗号（AI 常见错误）
        assertThat(SignalGenerateExe.extractJsonObject(
                "{\"name\":\"a\",\"conditions\":[{\"left\":\"close\",\"op\":\">\",\"right\":\"1\",}]}"))
                .isInstanceOf(java.util.Map.class);
    }

    @Test
    void throwsBizExceptionWhenNothingParses() {
        assertThatThrownBy(() -> SignalGenerateExe.extractJsonObject("完全没有 JSON 的文本"))
                .isInstanceOf(BizException.class).hasMessageContaining("合法 JSON");
        assertThatThrownBy(() -> SignalGenerateExe.extractJsonObject(null))
                .isInstanceOf(BizException.class);
    }

    @Test
    void fencedPreferredOverWholeWhenWholeIsGarbage() {
        // 整段不可解析 + 围栏内可解析 → 提取成功
        String text = "结果：\n```json\n{\"name\":\"a\",\"conditions\":[]}\n```";
        assertThat(SignalGenerateExe.extractJsonObject(text)).isInstanceOf(java.util.Map.class);
    }
}
