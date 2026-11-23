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
    org.springframework.boot.webmvc.error.ErrorAttributes errorAttributes;

    HttpClient client;

    @BeforeAll
    void login() throws Exception {
        client = Api.loginClient(port, "err_disc_probe");
    }

    /**
     * 代码层脱敏直接锁：{@code ErrorDisclosureConfig} 替换的 {@code ErrorAttributes}
     * bean 只放行四个公共键。这条**不依赖 classpath 是否含 devtools**、也不依赖
     * yaml 配置——是本类的主断言。删掉那个配置类，这里立刻红。
     *
     * <p>为什么不用 yaml 断言：devtools 的 post-processor 会把
     * {@code server.error.include-stacktrace} 覆写成 always（优先级高于 yaml），
     * 实测写 never 后重启仍泄漏——所以加固必须落在代码层，断言也跟着落在代码层。
     */
    @Test
    void errorAttributesBeanIsSanitized() {
        // 造一个带异常的请求，直接看 bean 吐什么键
        var attrs = errorAttributes.getErrorAttributes(
                new org.springframework.web.context.request.ServletWebRequest(
                        new org.springframework.mock.web.MockHttpServletRequest()),
                org.springframework.boot.web.error.ErrorAttributeOptions.of(
                        org.springframework.boot.web.error.ErrorAttributeOptions.Include.MESSAGE,
                        org.springframework.boot.web.error.ErrorAttributeOptions.Include.STACK_TRACE,
                        org.springframework.boot.web.error.ErrorAttributeOptions.Include.EXCEPTION,
                        org.springframework.boot.web.error.ErrorAttributeOptions.Include.BINDING_ERRORS));
        assertThat(attrs.keySet())
                .as("即便请求显式要求堆栈/message/exception/binding-errors，也不得出现")
                .doesNotContain("trace", "message", "exception", "errors");
        // 正向：公共键里该有的在（空 Mock 请求下 status/error/path 由容器填，
        // 直接调 bean 时可能缺——只钉 timestamp 必在，其余交给运行时断言）
        assertThat(attrs).containsKey("timestamp");
    }

    /** 响应体不得含堆栈痕迹（键名/栈帧/异常类名三种形态）。 */
    private void assertNoDisclosure(String label, String rawBody) {
        assertThat(rawBody).as("%s 不得含 trace 键", label).doesNotContain("\"trace\"");
        assertThat(rawBody).as("%s 不得含内部栈帧", label).doesNotContain("at com.cosine");
        assertThat(rawBody).as("%s 不得含异常类名", label).doesNotContain("java.lang.");
        assertThat(rawBody).as("%s 不得含 Spring 内部类", label).doesNotContain("org.springframework.");
    }

    /**
     * 参数畸形（非法 symbol）：M94 起一律 **400 + PARAM-INVALID**，
     * 且**体必须是干净的错误体**——无 trace、无栈帧、无类名。
     *
     * <p>此前是 500（领域层 IAE 冒到 Spring 兜底）：客户端把服务端当故障
     * （重试/告警），实际是自己传错了。修法是在**控制器边界**用
     * {@code Thscode.isValid} 显式校验后抛 {@code BizException("PARAM-INVALID")}
     * ——不用全局 IAE handler，因为仓内 288 处 IAE 里有一部分表达的是**程序缺陷**
     * （如 {@code ReportRenderExe} 的「缺少结构化报告产物」），把那些也吞成 400
     * 会掩盖 bug。
     */
    @Test
    void malformedParamErrorsAre400NotLeakingStackTrace() throws Exception {
        // 匿名面（GET 白名单里真有 stock/detail——M94 实测：/api/kline/* 不在
        // 白名单，匿名打是 401，此前初稿误当公共面）。游客能打，最要紧。
        for (String path : List.of(
                "/api/stock/detail?symbol=x",
                "/api/stock/detail?symbol=")) {
            var guest = Api.call(port, Api.newClient(), "GET", path);
            String body = guest.get("body") == null ? "" : guest.get("body").toString();
            assertNoDisclosure("guest GET " + path, body);
            assertThat(guest.get("status").asInt())
                    .as("guest GET %s 应是 400（参数非法，不是服务端故障）", path).isEqualTo(400);
        }
        // 认证面（kline 族需登录）：同样 400 + 干净体
        for (String path : List.of(
                "/api/kline/daily?symbol=x&days=5",
                "/api/kline/daily?symbol=&days=5",
                "/api/kline/daily/latest?symbol=not_a_code")) {
            var resp = Api.call(port, client, "GET", path);
            String body = resp.get("body") == null ? "" : resp.get("body").toString();
            assertNoDisclosure("GET " + path, body);
            assertThat(resp.get("status").asInt())
                    .as("GET %s 应是 400（参数非法）", path).isEqualTo(400);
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

    /**
     * M94：非法 symbol → **400 + PARAM-INVALID**，不是 500。500 会让客户端当
     * 服务端故障去重试/告警，而实际是自己传错了。覆盖全部实测过会 500 的入口
     * （kline daily/latest/minute/minute-range + stock detail + levels）。
     */
    @Test
    void illegalArgumentMapsTo400ParamInvalid() throws Exception {
        for (String path : List.of(
                "/api/kline/daily?symbol=x&days=5",
                "/api/kline/daily/latest?symbol=x",
                "/api/kline/minute?symbol=x",
                "/api/kline/minute-range?symbol=x",
                "/api/stock/detail?symbol=x",
                "/api/stock-analysis/levels?symbol=x")) {
            var resp = Api.call(port, client, "GET", path);
            assertThat(resp.get("status").asInt())
                    .as("%s 参数非法应 400 而非 500", path).isEqualTo(400);
            assertThat(resp.at("/body/errCode").asText())
                    .as("%s 错误码", path).isEqualTo("PARAM-INVALID");
            assertThat(resp.at("/body/errMessage").asText())
                    .as("%s 须说明哪里不合法", path).isNotBlank();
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
