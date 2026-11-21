package com.cosine.stock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.cosine.stock.infrastructure.provider.eastmoney.EastmoneyClient;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 个股详情聚合端点（stock-detail-groups 票）：公共 GET 匿名 200（空库 zero-shape
 * available=false 如实）；分组统计键 count/avg_change_pct 增量不破坏既有分组契约。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class StockDetailFlowTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final ObjectMapper JSON = new ObjectMapper();

    @LocalServerPort
    int port;

    @MockitoBean
    EastmoneyClient eastmoney;   // 挡真外呼（测试不出外网）；未打桩默认返回 null → 三区块降级路径

    @Autowired
    JdbcTemplate jdbc;

    HttpClient client() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    HttpResponse<String> get(String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .GET().build();
        return client().send(req, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void stockDetailAnonymousZeroShapeHonest() throws Exception {
        HttpResponse<String> res = get("/api/stock/detail?symbol=600519.SH");
        assertThat(res.statusCode()).isEqualTo(200);
        JsonNode body = JSON.readTree(res.body());
        // 空库：available=false + 如实 note（盘后管道未运行），但可用区块字段齐
        assertThat(body.get("available").asBoolean()).isFalse();
        assertThat(body.get("note").asText()).isNotBlank();
        assertThat(body.get("fund_flow").get("available").asBoolean()).isFalse();
        assertThat(body.get("institution").get("available").asBoolean()).isFalse();
        assertThat(body.get("finance").get("available").asBoolean()).isFalse();
        assertThat(body.get("news").get("available").asBoolean()).isFalse();
        // 名称面：instruments 空表回退 symbol 本身
        assertThat(body.get("name").asText()).isEqualTo("600519.SH");
    }

    /**
     * M45：东财三外呼按 symbol TTL 备忘——同 symbol 两次请求只打一次上游
     * （降级 note 同样入缓存防击穿）。用独有 symbol + clearInvocations 隔离
     * 计数，不依赖测试顺序。
     */
    @Test
    void eastmoneyCallsAreMemoizedPerSymbol() throws Exception {
        // 用两个独有不与其他用例重叠的 symbol（避免共享 context 的缓存先被建）
        String symbol = "000002.SZ";
        String other = "000004.SZ";
        clearInvocations(eastmoney);
        get("/api/stock/detail?symbol=" + symbol);
        get("/api/stock/detail?symbol=" + symbol);
        verify(eastmoney, times(1)).capitalFlow(symbol, 5);
        verify(eastmoney, times(1)).orgHoldings(symbol);
        verify(eastmoney, times(1)).announcements(symbol, 8);
        // 换 symbol = 新 key，该 symbol 的外呼各打一次（证明按 symbol 分 key 而非全局单槽）
        get("/api/stock/detail?symbol=" + other);
        verify(eastmoney, times(1)).capitalFlow(other, 5);
        verify(eastmoney, times(1)).orgHoldings(other);
        verify(eastmoney, times(1)).announcements(other, 8);
    }

    @Test
    void groupsShapeIncludesStatsKeys() throws Exception {
        HttpResponse<String> res = get("/api/watchlist/groups");
        // 匿名 401（用户级数据）——统计键在有登录态的 WatchlistApiFlowTest 侧回归；
        // 此处只锁「分组面未被统计增强破坏认证语义」
        assertThat(res.statusCode()).isEqualTo(401);
    }
}
