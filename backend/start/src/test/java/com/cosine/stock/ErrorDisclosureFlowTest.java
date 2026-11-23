package com.cosine.stock;

import com.cosine.stock.testsupport.Api;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M92 安全不变量：未处理异常（非 BizException）的 500 响应**不得回吐堆栈**。
 *
 * <p>发现的真实泄漏面：{@code GET /api/kline/daily?symbol=x} 传入非 thscode 形状
 * 的 symbol → 领域层抛 {@code IllegalArgumentException} → 落 Spring 内建
 * {@code /error} 兜底 → 响应体带完整 {@code trace}（内部类全名、包结构、调用链）。
 * 而该端点属**匿名可读公共面**（{@code WebSecurityConfig} GET 白名单）。
 *
 * <p><b>根因是 devtools</b>：{@code start/pom.xml} 带 {@code spring-boot-devtools}
 * （runtime/optional）。devtools 的 {@code DevToolsPropertyDefaultsPostProcessor}
 * 把 {@code server.error.include-stacktrace} 强制成 {@code always}——所以
 * {@code spring-boot:run} 起的实例回吐堆栈，而**测试 classpath 不含 devtools，
 * 测试里默认就是安全的**（这也是为什么「删掉配置测试仍绿」——见下方 {@link #errorAttributesConfigIsExplicitlyHardened()}）。
 * fat jar 侧 {@code spring-boot-maven-plugin} 默认 {@code excludeDevtools=true}，
 * 生产本不带 devtools；但配置不能依赖这个隐含前提。
 *
 * <p>因此本类锁**两件**：
 * <ol>
 *   <li>{@link #errorAttributesConfigIsExplicitlyHardened()}——{@code server.error.*}
 *       四条必须在 {@code Environment} 里显式取到加固值。这是配置面的直接回归锁：
 *       配置被删/被覆盖立刻红，且**不依赖测试 classpath 是否含 devtools**。</li>
 *   <li>{@link #malformedParamErrorsDoNotLeakStackTrace()} 等——运行时行为断言
 *       （belt）：即便配置在，响应体也不得带 trace/栈帧/类名。</li>
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ErrorDisclosureFlowTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    // @DynamicPropertySource 求值早于 @TempDir 注入，须自行建临时目录
    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("err-disc-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toString());
    }

    @LocalServerPort
    int port;

    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.core.env.Environment env;

    HttpClient client;

    @BeforeAll
    void login() throws Exception {
        client = Api.loginClient(port, "err_disc_probe");
    }

    /**
     * 配置面直接锁：{@code server.error.*} 四条必须显式加固。这条**不依赖
     * classpath 是否含 devtools**——是本类的主断言。删掉 application.yaml 里的
     * {@code server.error} 段，这里立刻红。
     */
    @Test
    void errorAttributesConfigIsExplicitlyHardened() {
        assertThat(env.getProperty("server.error.include-stacktrace"))
                .as("堆栈绝不外发").isEqualTo("never");
        assertThat(env.getProperty("server.error.include-message"))
                .as("异常 message 不外发").isEqualTo("never");
        assertThat(env.getProperty("server.error.include-exception"))
                .as("异常类名不外发").isEqualTo("false");
        assertThat(env.getProperty("server.error.include-binding-errors"))
                .as("绑定错误明细不外发").isEqualTo("never");
    }

    /** 响应体不得含堆栈痕迹（键名/栈帧/异常类名三种形态）。 */
    private void assertNoDisclosure(String label, String rawBody) {
        assertThat(rawBody).as("%s 不得含 trace 键", label).doesNotContain("\"trace\"");
        assertThat(rawBody).as("%s 不得含内部栈帧", label).doesNotContain("at com.cosine");
        assertThat(rawBody).as("%s 不得含异常类名", label).doesNotContain("java.lang.");
        assertThat(rawBody).as("%s 不得含 Spring 内部类", label).doesNotContain("org.springframework.");
    }

    /**
     * 参数畸形触发的未处理异常（领域层 IllegalArgumentException）：状态码可 400
     * 可 500，但**体必须是干净的错误体**——无 trace、无栈帧、无类名。
     */
    @Test
    void malformedParamErrorsDoNotLeakStackTrace() throws Exception {
        // 匿名面（GET 白名单）：游客也能打——这条是最要紧的
        for (String path : List.of(
                "/api/kline/daily?symbol=x&days=5",
                "/api/kline/daily?symbol=&days=5",
                "/api/kline/daily/latest?symbol=not_a_code")) {
            var guest = Api.call(port, Api.newClient(), "GET", path);
            String body = guest.get("body") == null ? "" : guest.get("body").toString();
            assertNoDisclosure("guest GET " + path, body);
            assertThat(guest.get("status").asInt())
                    .as("guest GET %s 应是 4xx/5xx 而非 2xx", path)
                    .isBetween(400, 599);
        }

        // 认证面同类畸形（类型转换失败 → MethodArgumentTypeMismatchException）
        for (String path : List.of(
                "/api/settings/llm/not-a-number",
                "/api/settings/notify/channels/not-a-number")) {
            var resp = Api.call(port, client, "PUT", path, "{}");
            String body = resp.get("body") == null ? "" : resp.get("body").toString();
            assertNoDisclosure("PUT " + path, body);
        }
    }

    /** 业务错误仍按结构化契约返回（加固不得把 errCode/errMessage 一起抹掉）。 */
    @Test
    void businessErrorsKeepStructuredContract() throws Exception {
        var resp = Api.call(port, client, "GET", "/api/backtest/runs/no_such_run");
        assertThat(resp.get("status").asInt()).isEqualTo(404);
        assertThat(resp.get("body").get("errCode").asText()).isEqualTo("BACKTEST-404");
        assertThat(resp.get("body").get("errMessage").asText()).isNotBlank();
        // 结构化错误体同样不得带堆栈（BizException 无栈，但防止被误改成带 trace）
        assertNoDisclosure("backtest 404", resp.get("body").toString());
    }
}
