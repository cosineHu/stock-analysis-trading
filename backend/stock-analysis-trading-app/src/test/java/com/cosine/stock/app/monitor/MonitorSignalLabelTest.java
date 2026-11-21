package com.cosine.stock.app.monitor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import com.cosine.stock.app.strategy.CustomSignalLibrary;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 告警 message 自定义信号名解析（TSP monitor.py `_signal_label` 移植）：
 * csg_ 字段显示库内名称而非字段 id；未知/损坏 fail-closed 回落字段原样。
 */
class MonitorSignalLabelTest {

    @TempDir
    Path dir;

    private static final ObjectMapper JSON = new ObjectMapper();

    private void writeSignal(String id, String name) throws Exception {
        Path ud = Files.createDirectories(
                dir.resolve("user_data").resolve("custom_signals").resolve("7"));
        Files.writeString(ud.resolve(id + ".json"), JSON.writeValueAsString(Map.of(
                "id", id, "name", name, "kind", "entry", "enabled", true,
                "conditions", List.of(Map.of(
                        "left", "close", "op", ">", "right", "10.4")))));
    }

    @Test
    void resolvesCustomSignalNameAndKeepsBuiltinAndUnknown() throws Exception {
        writeSignal("high", "高价突破");
        CustomSignalLibrary library = new CustomSignalLibrary(dir.toString());

        List<String> labels = MonitorEngineExe.resolveSignalLabels(library, 7,
                List.of("csg_high", "signal_macd_golden", "csg_absent"));

        assertThat(labels).containsExactly("高价突破", "signal_macd_golden", "csg_absent");
    }

    @Test
    void brokenDefinitionFallsBackToFieldId() throws Exception {
        Path ud = Files.createDirectories(
                dir.resolve("user_data").resolve("custom_signals").resolve("7"));
        Files.writeString(ud.resolve("bad.json"), JSON.writeValueAsString(Map.of(
                "id", "bad", "name", "坏", "kind", "entry",
                "conditions", List.of(Map.of("left", "ma20", "op", ">", "right", "1")))));
        CustomSignalLibrary library = new CustomSignalLibrary(dir.toString());

        assertThat(MonitorEngineExe.resolveSignalLabels(library, 7, List.of("csg_bad")))
                .containsExactly("csg_bad");
    }
}
