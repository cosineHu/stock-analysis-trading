package com.cosine.stock.app.market.executor;

import com.alibaba.cola.exception.BizException;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;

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

    @Test
    void parsesXlsxAndXlsIntoSameRowShape() throws Exception {
        for (boolean xlsx : new boolean[]{true, false}) {
            Workbook wb = xlsx ? new XSSFWorkbook() : new HSSFWorkbook();
            Sheet sheet = wb.createSheet("Sheet1");
            Row headerRow = sheet.createRow(0);
            headerRow.createCell(0).setCellValue("股票代码");
            headerRow.createCell(1).setCellValue("净流入(万元)");
            Row r1 = sheet.createRow(1);
            r1.createCell(0).setCellValue("600519");
            r1.createCell(1).setCellValue(1234.5);
            Row r2 = sheet.createRow(2);
            r2.createCell(0).setCellValue("000001");
            r2.createCell(1).setCellValue(-88);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            wb.close();

            List<String> header = new ArrayList<>();
            List<List<String>> rows = ExtDataFileExe.parseTable(
                    xlsx ? ".xlsx" : ".xls", out.toByteArray(), header);
            assertThat(header).containsExactly("股票代码", "净流入(万元)");
            assertThat(rows).hasSize(2);
            assertThat(rows.get(0).get(0)).isEqualTo("600519");
            assertThat(rows.get(0).get(1)).isEqualTo("1234.5");
            assertThat(rows.get(1).get(0)).isEqualTo("000001");
        }
    }

    @Test
    void excelBlankCellStaysNullNotZero() throws Exception {
        try (Workbook wb = new XSSFWorkbook()) {
            Sheet sheet = wb.createSheet();
            Row headerRow = sheet.createRow(0);
            headerRow.createCell(0).setCellValue("code");
            headerRow.createCell(1).setCellValue("amount");
            Row row = sheet.createRow(1);
            row.createCell(0).setCellValue("600519");
            // 第 1 列不创建（缺单元格）
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);

            List<String> cols = new ArrayList<>();
            List<List<String>> rows = ExtDataFileExe.parseTable(".xlsx", out.toByteArray(), cols);
            assertThat(rows.get(0).get(1)).isNull();
        }
    }

    @Test
    void corruptExcelIsHonestBadShape() {
        byte[] junk = "not an excel file".getBytes(StandardCharsets.UTF_8);
        Assertions.assertThatThrownBy(
                        () -> ExtDataFileExe.parseTable(".xlsx", junk, new ArrayList<>()))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("Excel 解析失败");
    }
}
