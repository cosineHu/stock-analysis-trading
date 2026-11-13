package com.cosine.stock;

import com.cosine.stock.testsupport.Api;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 扩展数据本地面（撤 EXTDATA-501 upload / detect-fields / series / fix-symbol 半边）：
 * <ul>
 *   <li>upload：CSV（含列名括号清洗 + symbol 归一）落 snapshot，rows 回读；</li>
 *   <li>detect-fields：字段推断 + symbol/code 候选列；</li>
 *   <li>timeseries：ingest 写日分区 + series intraday（时间列取 HH:MM:SS）与
 *       daily（近 N 分区每日一值）；</li>
 *   <li>fix-symbol：ingest 写入的裸 6 位代码被归一为 代码.交易所。</li>
 * </ul>
 * Excel（.xlsx/.xls）如实拒绝（本仓无解析依赖），路径正确性一并断言。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Timeout(value = 15, unit = TimeUnit.MINUTES)
@Testcontainers
class ExtDataFileFlowTest {

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("ext-data-file-s1");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
    }

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @LocalServerPort
    int port;

    @Autowired
    com.cosine.stock.infrastructure.storage.market.ExtDataStore extDataStore;

    HttpClient client;

    @BeforeAll
    void login() throws Exception {
        client = Api.loginClient(port, "aextfile");
    }

    @Test
    @Order(1)
    void uploadCsvCleansColumnsAndNormalizesSymbols() throws Exception {
        // 快照表：字段 symbol / 名称 / 净流入（上传 CSV 的列名带 (万元) 注释；
        // symbol 由 symbol_map 从「股票代码」列映射）
        createConfig("ext_upload", "上传表", "snapshot",
                "[{\"name\":\"symbol\"},{\"name\":\"名称\"},{\"name\":\"净流入\"}]",
                "{\"type\":\"mapped\",\"col\":\"股票代码\"}", null);

        String csv = "股票代码,名称,净流入(万元)\n"
                + "600519,贵州茅台,1234.5\n"
                + "000001,平安银行,-88\n";
        Multipart upload = postMultipart("/api/ext-data/ext_upload/upload", "data.csv", csv);
        assertThat(upload.status()).isEqualTo(200);
        assertThat(upload.json().get("status").asText()).isEqualTo("ok");
        assertThat(upload.json().get("rows").asInt()).isEqualTo(2);

        // rows：symbol 归一（6 开头 .SH / 其余 .SZ）+ 列名清洗后落盘
        var rows = Api.call(port, client, "GET", "/api/ext-data/ext_upload/rows?limit=10").get("body");
        assertThat(rows.get("total").asInt()).isEqualTo(2);
        assertThat(rows.at("/rows/0/symbol").asText()).isEqualTo("600519.SH");
        assertThat(rows.at("/rows/0/净流入").asText()).isEqualTo("1234.5");
        assertThat(rows.at("/rows/1/symbol").asText()).isEqualTo("000001.SZ");
        assertThat(rows.at("/rows/1/名称").asText()).isEqualTo("平安银行");
    }

    @Test
    @Order(2)
    void uploadRejectsExcelAndMissingFields() throws Exception {
        // Excel 如实拒绝并指明 CSV 路径
        Multipart excel = postMultipart("/api/ext-data/ext_upload/upload", "data.xlsx", "not really excel");
        assertThat(excel.status()).isEqualTo(400);
        assertThat(excel.json().at("/errMessage").asText()).contains("Excel 解析依赖本部署未引入");

        // 缺配置声明的字段
        Multipart missing = postMultipart("/api/ext-data/ext_upload/upload", "data.csv",
                "股票代码,名称\n600519,贵州茅台\n");
        assertThat(missing.status()).isEqualTo(400);
        assertThat(missing.json().at("/errMessage").asText()).contains("上传数据缺少字段: 净流入");

        // 不支持的扩展名
        Multipart bad = postMultipart("/api/ext-data/ext_upload/upload", "data.txt", "a,b\n1,2\n");
        assertThat(bad.status()).isEqualTo(400);
        assertThat(bad.json().at("/errMessage").asText()).contains("仅支持 CSV / Excel 文件");
    }

    @Test
    @Order(3)
    void detectFieldsInfersTypesAndCandidates() throws Exception {
        String csv = "代码,标的,名称,数值\n"
                + "600519,600519.SH,贵州茅台,12.5\n"
                + "000001,000001.SZ,平安银行,8\n";
        Multipart detect = postMultipart("/api/ext-data/detect-fields", "probe.csv", csv);
        assertThat(detect.status()).isEqualTo(200);
        assertThat(detect.json().get("rows").asInt()).isEqualTo(2);
        assertThat(detect.json().get("symbol_candidates").toString()).isEqualTo("[\"标的\"]");
        assertThat(detect.json().get("code_candidates").toString()).isEqualTo("[\"代码\"]");
        // 字段形状：name/dtype/label 逐键；数值列推断为 float（12.5 与 8 混合）
        var fields = detect.json().get("fields");
        assertThat(fields.get(0).get("name").asText()).isEqualTo("代码");
        assertThat(fields.get(0).get("label").asText()).isEqualTo("代码");
        assertThat(fields.get(3).get("dtype").asText()).isEqualTo("float");
        // Excel 同样如实拒绝
        Multipart excel = postMultipart("/api/ext-data/detect-fields", "probe.xlsx", "x");
        assertThat(excel.status()).isEqualTo(400);
        assertThat(excel.json().at("/errMessage").asText()).contains("Excel 解析依赖本部署未引入");
    }

    @Test
    @Order(4)
    void timeseriesIngestAndIntradaySeries() throws Exception {
        createConfig("ext_intraday", "日内表", "timeseries",
                "[{\"name\":\"symbol\"},{\"name\":\"时间\"},{\"name\":\"金额\"}]",
                "{\"time_field\":\"时间\",\"granularity\":\"intraday\"}");

        String body = "{\"date\":\"2026-01-08\",\"rows\":["
                + "{\"symbol\":\"600519\",\"时间\":\"2026-01-08 09:31:00\",\"金额\":\"10.5\"},"
                + "{\"symbol\":\"600519\",\"时间\":\"2026-01-08 09:32:00\",\"金额\":\"11.5\"},"
                + "{\"symbol\":\"000001\",\"时间\":\"2026-01-08 09:31:00\",\"金额\":\"2\"}]}";
        var ingest = Api.call(port, client, "POST", "/api/ext-data/ext_intraday/ingest", body);
        assertThat(ingest.get("status").asInt()).isEqualTo(200);
        assertThat(ingest.at("/body/date").asText()).isEqualTo("2026-01-08");
        assertThat(ingest.at("/body/rows").asInt()).isEqualTo(3);

        var series = Api.call(port, client, "GET",
                "/api/ext-data/ext_intraday/series?field=金额&date=2026-01-08").get("body");
        assertThat(series.get("granularity").asText()).isEqualTo("intraday");
        assertThat(series.get("date").asText()).isEqualTo("2026-01-08");
        assertThat(series.at("/items/600519.SH").toString())
                .isEqualTo("[[\"09:31:00\",10.5],[\"09:32:00\",11.5]]");
        assertThat(series.at("/items/000001.SZ").toString()).isEqualTo("[[\"09:31:00\",2.0]]");

        // 同日再 ingest 叠加（按 symbol+时间列去重保最后）
        var second = Api.call(port, client, "POST", "/api/ext-data/ext_intraday/ingest",
                "{\"date\":\"2026-01-08\",\"rows\":["
                        + "{\"symbol\":\"600519\",\"时间\":\"2026-01-08 09:32:00\",\"金额\":\"12.5\"}]}");
        assertThat(second.get("status").asInt()).isEqualTo(200);
        var merged = Api.call(port, client, "GET",
                "/api/ext-data/ext_intraday/series?field=金额&date=2026-01-08").get("body");
        assertThat(merged.at("/items/600519.SH").toString())
                .isEqualTo("[[\"09:31:00\",10.5],[\"09:32:00\",12.5]]");
    }

    @Test
    @Order(5)
    void dailySeriesGroupsByDateAndKeepsLastValue() throws Exception {
        createConfig("ext_daily", "日级表", "timeseries",
                "[{\"name\":\"symbol\"},{\"name\":\"date\"},{\"name\":\"净额\"}]", null);

        Api.call(port, client, "POST", "/api/ext-data/ext_daily/ingest",
                "{\"date\":\"2026-01-07\",\"rows\":["
                        + "{\"symbol\":\"600519\",\"date\":\"2026-01-07\",\"净额\":\"1\"},"
                        + "{\"symbol\":\"600519\",\"date\":\"2026-01-07\",\"净额\":\"3\"}]}");
        Api.call(port, client, "POST", "/api/ext-data/ext_daily/ingest",
                "{\"date\":\"2026-01-08\",\"rows\":["
                        + "{\"symbol\":\"600519\",\"date\":\"2026-01-08\",\"净额\":\"5\"}]}");

        var series = Api.call(port, client, "GET",
                "/api/ext-data/ext_daily/series?field=净额&days=10").get("body");
        assertThat(series.get("granularity").asText()).isEqualTo("daily");
        assertThat(series.get("date").asText()).isEqualTo("2026-01-07..2026-01-08");
        assertThat(series.get("days").asInt()).isEqualTo(2);
        // 同日多行取末个非空值（group_by.last）
        assertThat(series.at("/items/600519.SH").toString())
                .isEqualTo("[[\"2026-01-07\",3.0],[\"2026-01-08\",5.0]]");

        // 快照表不支持序列查询（上游 400 同语义）
        var snapshot = Api.call(port, client, "GET",
                "/api/ext-data/ext_upload/series?field=净流入");
        assertThat(snapshot.get("status").asInt()).isEqualTo(400);
        assertThat(snapshot.at("/body/errMessage").asText()).contains("仅时序扩展表支持序列查询");
    }

    @Test
    @Order(6)
    void fixSymbolNormalizesRawCodes() throws Exception {
        createConfig("ext_fix", "修复表", "snapshot",
                "[{\"name\":\"symbol\"},{\"name\":\"值\"}]", null);
        // 直写底层（绕过 ingest 的归一）模拟历史脏数据：裸 6 位代码
        List<Map<String, Object>> rows = new java.util.ArrayList<>();
        rows.add(new java.util.LinkedHashMap<>(Map.of("symbol", "600519", "值", "1")));
        rows.add(new java.util.LinkedHashMap<>(Map.of("symbol", "000001", "值", "2")));
        extDataStore.writeSnapshotRows("ext_fix", List.of("symbol", "值"), rows);

        var fix = Api.call(port, client, "POST", "/api/ext-data/ext_fix/fix-symbol").get("body");
        assertThat(fix.get("status").asText()).isEqualTo("ok");
        assertThat(fix.get("fixed_files").asInt()).isEqualTo(1);

        var read = Api.call(port, client, "GET", "/api/ext-data/ext_fix/rows").get("body");
        assertThat(read.at("/rows/0/symbol").asText()).isEqualTo("600519.SH");
        assertThat(read.at("/rows/1/symbol").asText()).isEqualTo("000001.SZ");

        // 再跑一次：已规范 → 不重写
        var again = Api.call(port, client, "POST", "/api/ext-data/ext_fix/fix-symbol").get("body");
        assertThat(again.get("fixed_files").asInt()).isZero();
    }

    // ── helpers ──

    private void createConfig(String id, String label, String mode, String fields, String pullJson)
            throws Exception {
        createConfig(id, label, mode, fields, null, pullJson);
    }

    private void createConfig(String id, String label, String mode, String fields,
                              String symbolMapJson, String pullJson) throws Exception {
        String body = "{\"id\":\"" + id + "\",\"label\":\"" + label + "\",\"mode\":\"" + mode
                + "\",\"fields\":" + fields
                + (symbolMapJson == null ? "" : ",\"symbol_map\":" + symbolMapJson)
                + (pullJson == null ? "" : ",\"pull\":" + pullJson) + "}";
        var resp = Api.call(port, client, "POST", "/api/ext-data", body);
        assertThat(resp.get("status").asInt()).isEqualTo(200);
    }

    private record Multipart(int status, com.fasterxml.jackson.databind.JsonNode json) {
    }

    private Multipart postMultipart(String path, String filename, String content) throws Exception {
        String boundary = "----junit" + System.nanoTime();
        String body = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"" + filename + "\"\r\n"
                + "Content-Type: text/csv\r\n\r\n"
                + content + "\r\n"
                + "--" + boundary + "--\r\n";
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        com.fasterxml.jackson.databind.JsonNode json;
        try {
            json = Api.JSON.readTree(response.body());
        } catch (Exception e) {
            json = Api.JSON.createObjectNode().put("raw", response.body());
        }
        return new Multipart(response.statusCode(), json);
    }
}
