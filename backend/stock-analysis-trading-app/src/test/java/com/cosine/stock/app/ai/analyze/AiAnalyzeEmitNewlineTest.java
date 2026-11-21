package com.cosine.stock.app.ai.analyze;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M61 回归锁：analyze 流 NDJSON 每事件必须换行结尾。真 LLM 路径（exe 侧 emit）
 * 此前不带 \n，与控制器心跳 ping 连行——逐行解析端（vendor/移动端）meta 被
 * 吞；CI 无 AI key 走不到该路径，FlowTest 的 no-AI 分支（控制器 line() 带 \n）
 * 一直是绿的盲区。单测直接锁 emit 契约。
 */
class AiAnalyzeEmitNewlineTest {

    @Test
    void everyEmittedEventIsNewlineTerminatedAndParsesAlone() throws Exception {
        List<String> lines = new ArrayList<>();
        AiAnalyzeExe.emit(lines::add, AiAnalyzeEvents.metaRecap("2026-11-19", null, null, "三大指数数据在位"));
        AiAnalyzeExe.emit(lines::add, AiAnalyzeEvents.delta("今日"));
        AiAnalyzeExe.emit(lines::add, AiAnalyzeEvents.done());

        assertThat(lines).hasSize(3);
        ObjectMapper mapper = new ObjectMapper();
        List<String> types = new ArrayList<>();
        for (String line : lines) {
            // 契约核心：以 \n 结尾（旧实现缺此行 → 与 ping 连行、meta 被吞）
            assertThat(line).endsWith("\n");
            JsonNode node = mapper.readTree(line);
            types.add(node.get("type").asText());
        }
        assertThat(types).containsExactly("meta", "delta", "done");
    }
}
