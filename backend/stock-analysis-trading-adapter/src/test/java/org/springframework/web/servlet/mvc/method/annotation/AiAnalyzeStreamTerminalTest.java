package org.springframework.web.servlet.mvc.method.annotation;

import com.cosine.stock.adapter.web.tsp.AiAnalyzeTspController;
import com.cosine.stock.app.ai.ModelFactory;
import com.cosine.stock.app.ai.analyze.AiAnalyzeExe;
import com.cosine.stock.app.user.executor.UserContextResolver;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * M130：AI 分析流的<b>终态兜底</b>契约。
 *
 * <p>缺陷背景：{@code stream()} 原先只 {@code catch (Exception)}。虚拟线程里抛
 * {@code Error}（{@code NoClassDefFoundError} / {@code OOM} / {@code StackOverflowError}）
 * 会穿透，emitter 永不 complete——客户端只收到 ping 心跳、等不到 {@code error}/{@code done}，
 * UI 空转到自身超时。真实事故：{@code app.paper.PaperRules} 缺类时
 * {@code streamStockAnalysis} 抛 {@code NoClassDefFoundError}，客户端 400 秒只拿到
 * {@code meta} + 18 个 {@code ping}。
 *
 * <p>本测试驱动真实 {@link ResponseBodyEmitter} 的 Handler（置于同包，可调包私有
 * {@code initialize}），断言三条：
 * <ol>
 *   <li>{@code Error} 也要落 {@code error} 终态事件（协议终止符），而不只是断流；</li>
 *   <li>终态事件写失败（客户端已断）时退化为 {@code completeWithError}，连接必须释放；</li>
 *   <li>正常路径不受影响（{@code done} 仍由业务侧发出）。</li>
 * </ol>
 */
class AiAnalyzeStreamTerminalTest {

    /** 真实序列化链捕获：把 emitter.send 的分片拼成 wire 文本。 */
    static class CapturingEmitter extends ResponseBodyEmitter {
        final StringBuilder wire = new StringBuilder();
        volatile boolean completed;
        volatile Throwable error;
        volatile boolean failSend;

        CapturingEmitter() {
            super(0L);
            try {
                initialize(new Handler() {
                    @Override
                    public void send(Object data, MediaType mediaType) throws IOException {
                        if (failSend) {
                            throw new IOException("broken pipe");
                        }
                        wire.append(data);
                    }

                    @Override
                    public void send(java.util.Set<DataWithMediaType> items) throws IOException {
                        for (DataWithMediaType item : items) {
                            send(item.getData(), item.getMediaType());
                        }
                    }

                    @Override
                    public void complete() {
                        completed = true;
                    }

                    @Override
                    public void completeWithError(Throwable failure) {
                        error = failure;
                        completed = true;
                    }

                    @Override
                    public void onTimeout(Runnable callback) {
                    }

                    @Override
                    public void onError(java.util.function.Consumer<Throwable> callback) {
                    }

                    @Override
                    public void onCompletion(Runnable callback) {
                    }
                });
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** 用 CapturingEmitter 替换 controller 产出的 emitter（同包可见的测试接缝）。 */
    static class TestableController extends AiAnalyzeTspController {
        final CapturingEmitter emitter = new CapturingEmitter();

        TestableController(AiAnalyzeExe exe, ModelFactory factory) {
            super(Mockito.mock(UserContextResolver.class), exe, factory, "k", "u", "m");
        }

        @Override
        public ResponseBodyEmitter newEmitter() {
            return emitter;
        }
    }

    @Test
    void errorIsConvertedToTerminalEvent() throws Exception {
        AiAnalyzeExe exe = Mockito.mock(AiAnalyzeExe.class);
        // 业务侧抛 Error（不是 Exception）——模拟缺类
        Mockito.doThrow(new NoClassDefFoundError("com/cosine/stock/app/paper/PaperRules"))
                .when(exe).streamStockAnalysis(Mockito.anyString(), Mockito.anyString(),
                        Mockito.any());
        TestableController controller = new TestableController(exe, configuredFactory());

        ResponseEntity<ResponseBodyEmitter> response =
                controller.stockAnalyze(java.util.Map.of("symbol", "600519.SH"));
        CapturingEmitter emitter = (CapturingEmitter) response.getBody();
        assertThat(emitter).isNotNull();
        awaitCompletion(emitter);

        assertThat(emitter.completed).isTrue();
        assertThat(emitter.wire).contains("\"type\":\"error\"");
        assertThat(emitter.wire).contains("PaperRules");
        // 硬截断（completeWithError）不应是首选路径
        assertThat(emitter.error).isNull();
    }

    @Test
    void sendFailureFallsBackToCompleteWithError() throws Exception {
        AiAnalyzeExe exe = Mockito.mock(AiAnalyzeExe.class);
        Mockito.doThrow(new StackOverflowError("boom"))
                .when(exe).streamStockAnalysis(Mockito.anyString(), Mockito.anyString(),
                        Mockito.any());
        TestableController controller = new TestableController(exe, configuredFactory());
        CapturingEmitter emitter = controller.emitter;
        emitter.failSend = true;   // 客户端已断：error 事件写不出去

        controller.stockAnalyze(java.util.Map.of("symbol", "600519.SH"));
        awaitCompletion(emitter);

        assertThat(emitter.completed).isTrue();
        assertThat(emitter.error).isNotNull();
        assertThat(emitter.error).isInstanceOf(StackOverflowError.class);
    }

    @Test
    void normalPathStillEndsWithBusinessTerminal() throws Exception {
        AiAnalyzeExe exe = Mockito.mock(AiAnalyzeExe.class);
        Mockito.doAnswer(inv -> {
            @SuppressWarnings("unchecked")
            java.util.function.Consumer<String> out = inv.getArgument(2);
            out.accept("{\"type\":\"meta\"}\n");
            out.accept("{\"type\":\"done\"}\n");
            return null;
        }).when(exe).streamStockAnalysis(Mockito.anyString(), Mockito.anyString(), Mockito.any());
        TestableController controller = new TestableController(exe, configuredFactory());

        controller.stockAnalyze(java.util.Map.of("symbol", "600519.SH"));
        awaitCompletion(controller.emitter);

        assertThat(controller.emitter.completed).isTrue();
        assertThat(controller.emitter.wire).contains("\"type\":\"done\"");
        assertThat(controller.emitter.error).isNull();
    }

    /**
     * AI 已配置的 factory：{@code ModelFactory.isConfigured} 是 static，无法 stub，
     * 而 controller 走的是实例调用——故用真实实例 + 构造期传入非空三参（"k"/"u"/"m"）
     * 让 static 判定为真，不依赖 mock。
     */
    private static ModelFactory configuredFactory() {
        return new ModelFactory();
    }

    private static void awaitCompletion(CapturingEmitter emitter) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!emitter.completed && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertThat(emitter.completed).as("emitter 必须在超时前完成（否则客户端只收到 ping）").isTrue();
    }
}
