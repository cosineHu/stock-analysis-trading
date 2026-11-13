package com.cosine.stock.app.market.executor;

import org.junit.jupiter.api.Test;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 扩展数据上传的解析纯函数（撤 EXTDATA-501 的解析半边）：
 * 编码回退（UTF-8 → GB18030）、CSV 引号/CRLF、分隔符判定、列名清洗去重、
 * symbol 归一两级（维表优先 / 6 开头 .SH 兜底）、dtype 推断。
 *
 * <p>不发网络、不落盘——真 upload 端到端在 {@code ExtDataFileFlowTest}。
 */
final class ExtDataFileExeTest {

    @Test
    void decodesGbkFallbackWhenUtf8Fails() {
        byte[] gbk = "代码,名称\n600519,贵州茅台\n".getBytes(Charset.forName("GB18030"));
        assertThat(ExtDataFileExe.decode(gbk)).contains("贵州茅台");
    }

    @Test
    void parsesQuotedFieldsAndCrlf() {
        List<String> header = new ArrayList<>();
        List<List<String>> rows = ExtDataFileExe.parseCsv(
                "\uFEFFa,b\r\n1,\"x,y\"\r\n2,\"he said \"\"hi\"\"\"\r\n", header);
        assertThat(header).containsExactly("a", "b");
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).get(1)).isEqualTo("x,y");
        assertThat(rows.get(1).get(1)).isEqualTo("he said \"hi\"");
    }

    @Test
    void detectsTabAndSemicolonDelimiters() {
        assertThat(ExtDataFileExe.detectDelimiter("a\tb\tc\n1\t2\t3")).isEqualTo('\t');
        assertThat(ExtDataFileExe.detectDelimiter("a;b;c\n1;2;3")).isEqualTo(';');
        assertThat(ExtDataFileExe.detectDelimiter("single")).isEqualTo(',');
    }

    @Test
    void cleansColumnNamesAndDedupesWithSuffix() {
        assertThat(ExtDataFileExe.cleanColumnNames(
                List.of("净流入(万元)", " 名称 ", "净流入(元)", "净流入")))
                .containsExactly("净流入", "名称", "净流入_2", "净流入_3");
    }

    /** 归一：含点保持原样；维表命中优先；否则 6 开头 .SH、其余 .SZ；非 6 位原样。 */
    @Test
    void normalizesSymbolsWithLookupFirst() {
        Map<String, String> lookup = Map.of("000001", "000001.SZ");
        assertThat(ExtDataFileExe.normalizeSymbol("600519.SH", lookup)).isEqualTo("600519.SH");
        assertThat(ExtDataFileExe.normalizeSymbol("600519", lookup)).isEqualTo("600519.SH");
        assertThat(ExtDataFileExe.normalizeSymbol("000001", lookup)).isEqualTo("000001.SZ");
        assertThat(ExtDataFileExe.normalizeSymbol("830001", Map.of()))
                .isEqualTo("830001.SZ");   // 非 6 开头 → .SZ 兜底（上游同规则）
        assertThat(ExtDataFileExe.normalizeSymbol("abc", Map.of())).isEqualTo("abc");
        assertThat(ExtDataFileExe.normalizeSymbol(null, Map.of())).isNull();
    }

    @Test
    void infersDtypesFromSamples() {
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(row("i", "12", "f", "12.5", "b", "true", "s", "abc"));
        rows.add(row("i", "13", "f", "8", "b", "false", "s", "600519"));
        assertThat(ExtDataFileExe.inferDtype(rows, "i")).isEqualTo("int");
        assertThat(ExtDataFileExe.inferDtype(rows, "f")).isEqualTo("float");
        assertThat(ExtDataFileExe.inferDtype(rows, "b")).isEqualTo("bool");
        assertThat(ExtDataFileExe.inferDtype(rows, "s")).isEqualTo("string");
    }

    @Test
    void suffixOfHandlesCaseAndMissingDot() {
        assertThat(ExtDataFileExe.suffixOf("A.CSV")).isEqualTo(".csv");
        assertThat(ExtDataFileExe.suffixOf("noext")).isEmpty();
        assertThat(ExtDataFileExe.suffixOf(null)).isEmpty();
    }

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            row.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return row;
    }
}
