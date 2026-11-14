package com.cosine.stock.app.valuation;

import com.cosine.stock.app.data.executor.SystemDataSourceKeys;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.valuation.ValuationSnapshotRepository;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Date;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.EncodedResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.web.reactive.function.client.WebClient;
import org.testcontainers.containers.PostgreSQLContainer;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M2-08 S2：{@link ValuationRefreshExe} 手工装配缝（不起 Spring）——
 * 真 PG 容器（V11 迁移直灌）+ WireMock 假 fuyao。覆盖：fixture 落库（含
 * 数值字符串/null 语义往返 + X-api-key/thscodes 请求形状）、100 只批量切分、
 * 3002 未就绪停批不落行、第二批失败中止已落批次保留、非法代码剔除、
 * refreshAsync 单飞落库冒烟。
 */
@Tag("integration")
class ValuationRefreshExeTest {

    static final String PATH = "/api/a-share/valuations/snapshot";

    /** 与 infrastructure AbstractPersistenceTest 同镜像；单例容器跨类复用起见 static。 */
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    static final WireMockServer WIREMOCK = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());

    static final LocalDate DAY = LocalDate.now();

    static final JdbcTemplate JDBC;
    static final ValuationRefreshExe EXE;
    /** 记录型 sleeper：退避不真睡（断言零重试路径用）。 */
    static final List<Duration> SLEEPS = new ArrayList<>();

    static final String ERROR_3002 =
            "{\"code\":3002,\"message\":\"data not ready yet\",\"request_id\":\"req-3002-001\",\"data\":null}";
    static final String ERROR_1001 =
            "{\"code\":1001,\"message\":\"invalid params\",\"request_id\":\"req-1001-001\",\"data\":null}";

    static {
        POSTGRES.start();
        WIREMOCK.start();
        DriverManagerDataSource ds = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        JDBC = new JdbcTemplate(ds);
        try (var conn = ds.getConnection()) {
            ScriptUtils.executeSqlScript(conn, new EncodedResource(v11Script(), StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("V11 migration apply failed", e);
        }
        try {
            EXE = new ValuationRefreshExe(
                    new FuyaoClient(WebClient.builder().baseUrl(WIREMOCK.baseUrl()).build(), SLEEPS::add),
                    new ValuationSnapshotRepository(JDBC),
                    systemKeys(),
                    new ParquetEnrichedRepository(
                            Files.createTempDirectory("valuation-refresh-app-test").toString()),
                    0L);   // 批间隔 0：测试不真睡
        } catch (Exception e) {
            throw new IllegalStateException("assembly failed", e);
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            WIREMOCK.stop();
            POSTGRES.stop();
        }, "valuation-refresh-app-test-stop"));
    }

    /** 密钥边界断言（不回显）：env FUYAO_API_KEY 在场时只断言非空——失败消息
     * 不得携带明文 key；env 缺失时凭证池回退路径断言确定值 k-test。 */
    static void assertSentKeyNoEcho(String sentKey) {
        String env = System.getenv("FUYAO_API_KEY");
        if (env == null || env.isBlank()) {
            assertThat(sentKey).isEqualTo("k-test");
        } else {
            assertThat(sentKey).isNotBlank();
        }
    }

    static SystemDataSourceKeys systemKeys() {
        return provider -> Optional.of("k-test");
    }

    /** V11 迁移脚本：优先测试类路径（infrastructure 主 jar 随依赖在），兜底相对路径。 */
    static Resource v11Script() throws Exception {
        var url = ValuationRefreshExeTest.class.getResource("/db/migration/V11__valuation_snapshots.sql");
        if (url != null) {
            return new InputStreamResource(url.openStream());
        }
        return new FileSystemResource(
                "../stock-analysis-trading-infrastructure/src/main/resources/db/migration/V11__valuation_snapshots.sql");
    }

    @BeforeEach
    void reset() {
        WIREMOCK.resetAll();
        SLEEPS.clear();
    }

    // ------------------------------------------------------------- stub/断言辅助

    /** 按 thscodes 精确匹配的估值快照 stub（两批不同响应由此区分）。 */
    static void stubValuations(String thscodesParam, String body) {
        WIREMOCK.stubFor(get(urlPathEqualTo(PATH))
                .withQueryParam("thscodes", equalTo(thscodesParam))
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody(body)));
    }

    /** code=0 信封，item 每标的 pe_ttm 统一取值（批量落库值验证用）。 */
    static String okBody(List<String> codes, double peTtm) {
        StringBuilder sb = new StringBuilder("{\"code\":0,\"message\":\"ok\",\"request_id\":\"req-batch\",")
                .append("\"data\":{\"item\":[");
        for (int i = 0; i < codes.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"thscode\":\"").append(codes.get(i)).append("\",\"pe_ttm\":").append(peTtm).append('}');
        }
        return sb.append("]}}").toString();
    }

    static String join(List<String> codes) {
        return String.join(",", codes);
    }

    static Integer count(String thscode) {
        return JDBC.queryForObject(
                "SELECT count(*) FROM valuation_snapshots WHERE thscode = ?", Integer.class, thscode);
    }

    // ------------------------------------------------------------------ 用例

    @Test
    void refreshLandsFixtureRowsWithRequestShape() {
        // 两形态数值 + null=未披露：线格式容错贯通到落库
        stubValuations("600001.SH,000001.SZ", """
                {"code":0,"message":"ok","request_id":"req-val-001","data":{"item":[
                  {"thscode":"600001.SH","pe_ttm":15.5,"pe_mrq":"15.2","pb_mrq":2.5,"ps_ttm":1.8,"pcf_ttm":null},
                  {"thscode":"000001.SZ","pe_ttm":null,"pe_mrq":null,"pb_mrq":"3.42","ps_ttm":null,"pcf_ttm":9.9}
                ]}}
                """);

        ValuationRefreshExe.RefreshResult result =
                EXE.refresh(List.of("600001.SH", "000001.SZ"));

        assertThat(result.batches()).isEqualTo(1);
        assertThat(result.rows()).isEqualTo(2);
        assertThat(result.notReady()).isFalse();

        var request = WIREMOCK.findAll(getRequestedFor(urlPathEqualTo(PATH))).get(0);
        assertSentKeyNoEcho(request.getHeader("X-api-key"));
        assertThat(request.getUrl()).contains("thscodes=600001.SH,000001.SZ");

        Map<String, Object> sh = JDBC.queryForMap("""
                SELECT pe_ttm, pe_mrq, pb_mrq, ps_ttm, pcf_ttm, trade_date
                FROM valuation_snapshots WHERE thscode = '600001.SH'
                """);
        assertThat(((Number) sh.get("pe_ttm")).doubleValue()).isEqualTo(15.5);
        assertThat(((Number) sh.get("pe_mrq")).doubleValue()).isEqualTo(15.2);   // 数值字符串形态入库
        assertThat(((Number) sh.get("pb_mrq")).doubleValue()).isEqualTo(2.5);
        assertThat(sh.get("pcf_ttm")).isNull();   // 未披露语义保留
        assertThat(sh.get("trade_date")).isEqualTo(Date.valueOf(DAY));

        Map<String, Object> sz = JDBC.queryForMap(
                "SELECT pe_ttm, pb_mrq, pcf_ttm FROM valuation_snapshots WHERE thscode = '000001.SZ'");
        assertThat(sz.get("pe_ttm")).isNull();
        assertThat(((Number) sz.get("pb_mrq")).doubleValue()).isEqualTo(3.42);
        assertThat(((Number) sz.get("pcf_ttm")).doubleValue()).isEqualTo(9.9);
    }

    @Test
    void refreshSplitsBatchesOfAtMost100AndUnionsAllCodes() {
        List<String> codes = new ArrayList<>();
        for (int i = 0; i < 151; i++) {
            codes.add(String.format("%06d.SH", 600000 + i));
        }
        List<String> batch1 = codes.subList(0, 100);
        List<String> batch2 = codes.subList(100, 151);
        stubValuations(join(batch1), okBody(batch1, 11.0));
        stubValuations(join(batch2), okBody(batch2, 22.0));

        ValuationRefreshExe.RefreshResult result = EXE.refresh(codes);

        assertThat(result.batches()).isEqualTo(2);
        assertThat(result.notReady()).isFalse();

        var requests = WIREMOCK.findAll(getRequestedFor(urlPathEqualTo(PATH)));
        assertThat(requests).hasSize(2);
        List<String> requested = new ArrayList<>();
        for (var request : requests) {
            String param = request.getUrl().substring(request.getUrl().indexOf("thscodes=") + "thscodes=".length());
            List<String> codesInBatch = Arrays.asList(param.split(","));
            assertThat(codesInBatch.size()).isLessThanOrEqualTo(100);
            requested.addAll(codesInBatch);
        }
        assertThat(requested).containsExactlyElementsOf(codes);   // 两批并集=全集、批内保序

        // 两批返回不同 pe_ttm → 两批都真实落库
        assertThat(result.rows()).isEqualTo(151);
        assertThat(JDBC.queryForObject(
                "SELECT count(*) FROM valuation_snapshots WHERE thscode LIKE '6000%.SH' AND pe_ttm = 11.0",
                Integer.class)).isEqualTo(100);
        assertThat(JDBC.queryForObject(
                "SELECT count(*) FROM valuation_snapshots WHERE thscode LIKE '6001%.SH' AND pe_ttm = 22.0",
                Integer.class)).isEqualTo(51);
    }

    @Test
    void notReady3002StopsWithoutRows() {
        stubValuations("000004.SZ,000006.SZ", ERROR_3002);

        ValuationRefreshExe.RefreshResult result =
                EXE.refresh(List.of("000004.SZ", "000006.SZ"));

        assertThat(result.batches()).isEqualTo(1);
        assertThat(result.rows()).isZero();
        assertThat(result.notReady()).isTrue();
        assertThat(count("000004.SZ")).isZero();   // 不落任何行（不造数据）
        assertThat(count("000006.SZ")).isZero();
        assertThat(WIREMOCK.findAll(getRequestedFor(urlPathEqualTo(PATH)))).hasSize(1);   // 停批：不重试不续拉
        assertThat(SLEEPS).isEmpty();
    }

    @Test
    void secondBatchFailureAbortsKeepsFirstBatchRows() {
        List<String> codes = new ArrayList<>();
        for (int i = 0; i < 151; i++) {
            codes.add(String.format("%06d.SZ", 300000 + i));
        }
        List<String> batch1 = codes.subList(0, 100);
        List<String> batch2 = codes.subList(100, 151);
        stubValuations(join(batch1), okBody(batch1, 5.0));
        stubValuations(join(batch2), ERROR_1001);   // 调用方错误（零重试）

        ValuationRefreshExe.RefreshResult result = EXE.refresh(codes);   // 不抛

        assertThat(result.batches()).isEqualTo(2);   // 已尝试批数（含失败批）：与 rows=100 对账
        assertThat(result.rows()).isEqualTo(100);
        assertThat(result.notReady()).isFalse();
        assertThat(JDBC.queryForObject(
                "SELECT count(*) FROM valuation_snapshots WHERE thscode LIKE '3000%.SZ'", Integer.class))
                .isEqualTo(100);   // 已落批次保留
        assertThat(count("300100.SZ")).isZero();   // 失败批不落行
    }

    @Test
    void invalidCodesDroppedFromRequest() {
        stubValuations("600001.SH,600002.SH", okBody(List.of("600001.SH", "600002.SH"), 1.0));

        ValuationRefreshExe.RefreshResult result =
                EXE.refresh(Arrays.asList("600001.SH", "abc", "600002", "12ab34"));

        assertThat(result.batches()).isEqualTo(1);
        assertThat(result.rows()).isEqualTo(2);   // 600002 裸代码规范化为 600002.SH 后入批
        var request = WIREMOCK.findAll(getRequestedFor(urlPathEqualTo(PATH))).get(0);
        assertThat(request.getUrl()).contains("thscodes=600001.SH,600002.SH");
    }

    @Test
    void refreshAsyncLandsRowEventually() {
        stubValuations("600001.SH", okBody(List.of("600001.SH"), 30.0));

        EXE.refreshAsync(List.of("600001.SH"));

        // 单飞线程异步落库：≤5s 轮询到行（upsert 同键覆盖 → 以本轮值 30.0 为准）
        long deadline = System.currentTimeMillis() + 5_000;
        Double pe = null;
        while (System.currentTimeMillis() < deadline) {
            List<Double> values = JDBC.queryForList(
                    "SELECT pe_ttm FROM valuation_snapshots WHERE thscode = '600001.SH' AND trade_date = ?",
                    Double.class, Date.valueOf(DAY));
            if (!values.isEmpty()) {
                pe = values.get(0);
                if (pe != null && pe == 30.0) {
                    break;
                }
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        assertThat(pe).isEqualTo(30.0);
    }
}
