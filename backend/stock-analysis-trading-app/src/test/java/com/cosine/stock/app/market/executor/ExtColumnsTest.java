package com.cosine.stock.app.market.executor;

import com.cosine.stock.infrastructure.storage.market.ExtDataStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ext_ 评估列命名层契约锁（M140）：合成消毒（Unicode 口径——中文字段名保留，
 * ASCII {@code \w} 缺省语义会把中文整段换下划线=静默漂移）、显示投影键双下划线、
 * 反查只认时序配置（snapshot 落 unknown 响亮失败）。
 */
class ExtColumnsTest {

    @TempDir
    Path tempDir;

    private static void writeConfig(Path dataDir, String id, String mode, List<String> fields) {
        StringBuilder json = new StringBuilder("{\"id\":\"" + id + "\",\"label\":\"" + id
                + "\",\"mode\":\"" + mode + "\",\"fields\":[");
        for (int i = 0; i < fields.size(); i++) {
            if (i > 0) {
                json.append(',');
            }
            json.append("{\"name\":\"").append(fields.get(i)).append("\"}");
        }
        json.append("]}");
        try {
            Path dir = dataDir.resolve("ext_data").resolve(id);
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("config.json"), json.toString());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void columnNameSanitizesNonWordButKeepsCjk() {
        // 特殊字符 → _
        assertThat(ExtColumns.columnName("my-table", "net flow"))
                .isEqualTo("ext_my_table_net_flow");
        // 中文保留（Unicode \W 口径；ASCII \w 缺省会把中文换 _ ——上游漂移防线）
        assertThat(ExtColumns.columnName("north", "净流入"))
                .isEqualTo("ext_north_净流入");
        // 评估列前缀形态判定
        assertThat(ExtColumns.isExtColumn("ext_a_b")).isTrue();
        assertThat(ExtColumns.isExtColumn("close")).isFalse();
        assertThat(ExtColumns.isExtColumn(null)).isFalse();
    }

    @Test
    void displayKeyUsesDoubleUnderscoreRawField() {
        assertThat(ExtColumns.displayKey("north", "净流入")).isEqualTo("north__净流入");
    }

    @Test
    void parseDisplaySpecSplitsIdFieldAndRejectsTimeSuffix() {
        var spec = ExtColumns.parseDisplaySpec("north.净流入");
        assertThat(spec.configId()).isEqualTo("north");
        assertThat(spec.field()).isEqualTo("净流入");
        // @盘中时点 spec 明确拒绝（不静默忽略——用户以为拿的是那个时点的值）
        assertThatThrownBy(() -> ExtColumns.parseDisplaySpec("north.flow@09:35"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("时点");
        assertThatThrownBy(() -> ExtColumns.parseDisplaySpec("nofield"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void resolveMatchesTimeseriesOnlyAndUnknownForSnapshot() {
        writeConfig(tempDir, "flow_ts", "timeseries", List.of("净流入", "note"));
        writeConfig(tempDir, "gn_snap", "snapshot", List.of("所属概念"));
        ExtDataStore store = new ExtDataStore(tempDir.toString());

        var resolved = ExtColumns.resolve(
                List.of(ExtColumns.columnName("flow_ts", "净流入"), "close",
                        ExtColumns.columnName("gn_snap", "所属概念"),
                        ExtColumns.columnName("ghost", "x")),
                store);
        // 时序声明字段命中
        assertThat(resolved.known()).containsOnlyKeys(ExtColumns.columnName("flow_ts", "净流入"));
        assertThat(resolved.known().get(ExtColumns.columnName("flow_ts", "净流入")))
                .isEqualTo(new ExtColumns.Target("flow_ts", "净流入"));
        // snapshot 表列落 unknown（评估面 fail-closed loud）+ 幽灵列落 unknown
        assertThat(resolved.unknown()).containsExactly(
                ExtColumns.columnName("gn_snap", "所属概念"), ExtColumns.columnName("ghost", "x"));
        assertThat(resolved.hasExtReferences()).isTrue();
    }

    @Test
    void resolveIgnoresNonExtColumnsAndDedups() {
        var resolved = ExtColumns.resolve(List.of("close", "close"), new ExtDataStore(tempDir.toString()));
        assertThat(resolved.known()).isEmpty();
        assertThat(resolved.unknown()).isEmpty();
    }

    @Test
    void declaredFieldsReadsConfigOrder() {
        writeConfig(tempDir, "flow_ts", "timeseries", List.of("净流入", "note"));
        ExtDataStore store = new ExtDataStore(tempDir.toString());
        var config = store.get("flow_ts").orElseThrow();
        assertThat(ExtColumns.declaredFields(config)).containsExactly("净流入", "note");
    }
}
