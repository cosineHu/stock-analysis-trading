package org.springframework.web.servlet.mvc.method.annotation;

import com.cosine.stock.adapter.web.tsp.NdjsonStreams;
import com.cosine.stock.client.util.SafeEcho;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * NdjsonStreams 契约锁（M139 Site 2：七控制器共享流泵）——测试置于 Spring 包
 * （ResponseBodyEmitter.Handler 包私有，同 M130 AiAnalyzeStreamTerminalTest 先例）。
 *
 * <p>核心语义 = M130 教训的泛化形态：<b>handler 抛 Error 也必须终态</b>——
 * 客户端按「收到 error 或 done」判流结束，实现里 catch(Exception) 是缺陷类。
 */
class NdjsonStreamsTest {

    /** 捕获桩：真 initialize + 逐行收集（M130 CapturingEmitter 同手法）。 */
    static class CapturingEmitter extends ResponseBodyEmitter {
        final List<String> sent = new java.util.ArrayList<>();

        CapturingEmitter() {
            super(0L);
            try {
                initialize(new Handler() {
                    @Override
                    public void send(Object data, org.springframework.http.MediaType mediaType) {
                        sent.add(String.valueOf(data));
                    }

                @Override
                public void send(java.util.Set<DataWithMediaType> items)
                        throws java.io.IOException { }

                @Override
                public void complete() {
                    completed.set(true);
                }

                @Override
                public void completeWithError(Throwable failure) {
                    failed.set(failure);
                }

                @Override
                public void onTimeout(Runnable callback) { }

                @Override
                public void onError(java.util.function.Consumer<Throwable> callback) { }

                @Override
                public void onCompletion(Runnable callback) { }
                });
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }

        final AtomicBoolean completed = new AtomicBoolean();
        final AtomicReference<Throwable> failed = new AtomicReference<>();
    }

    private static void awaitUntil(AtomicBoolean flag) {
        long deadline = System.currentTimeMillis() + 5_000;
        while (!flag.get() && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(20); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
        }
    }

    @Test
    void normalHandlerGetsLinesThenComplete() throws Exception {
        CapturingEmitter emitter = new CapturingEmitter();
        NdjsonStreams.run("t-", () -> emitter, () -> Map.of("type", "ping"),
                out -> {
                    out.accept(NdjsonStreams.line(Map.of("type", "meta")));
                    out.accept(NdjsonStreams.line(Map.of("type", "done")));
                });
        // 虚拟线程异步执行——轮询等终态翻转
        awaitUntil(emitter.completed);
        assertThat(emitter.sent).contains(
                NdjsonStreams.line(Map.of("type", "meta")),
                NdjsonStreams.line(Map.of("type", "done")));
        assertThat(emitter.failed.get()).isNull();
    }

    @Test
    void errorEscapingHandlerStillTerminatesWithErrorEvent() throws Exception {
        // M130 缺陷类的通用锁：Error（不止 Exception）逃逸 → error 事件 + complete
        CapturingEmitter emitter = new CapturingEmitter();
        NdjsonStreams.run("t-err", () -> emitter, () -> Map.of("type", "ping"),
                out -> {
                    out.accept(NdjsonStreams.line(Map.of("type", "meta")));
                    throw new NoClassDefFoundError("app/paper/PaperRules");
                });
        awaitUntil(emitter.completed);
        assertThat(emitter.completed.get()).isTrue();
        // SafeEcho 保留 [a-zA-Z0-9._-]：message "app/paper/PaperRules" 洗成
        // "apppaperPaperRules"——error 事件在位 + 异常 message 残迹被携带即终态成立
        assertThat(emitter.sent).anySatisfy(line ->
                assertThat(line).contains("\"type\":\"error\"")
                        .contains(SafeEcho.sanitize("app/paper/PaperRules")));
        // 终态前已收 meta
        assertThat(emitter.sent.get(0)).contains("\"type\":\"meta\"");
    }

    /** send 即抛的破损 emitter（不可继承 final 类 → 独立子类形态）。 */
    static class BrokenEmitter extends CapturingEmitter {
        @Override
        public void send(Object data, org.springframework.http.MediaType mediaType)
                throws java.io.IOException {
            throw new IllegalStateException("broken");
        }
    }

    @Test
    void failTerminalFallsBackToCompleteWithErrorWhenSendBroken() throws Exception {
        // emitter 已破损（send 抛）→ 兜底退化为 completeWithError 至少释放连接
        BrokenEmitter emitter = new BrokenEmitter();
        NdjsonStreams.run("t-broken", () -> emitter, () -> Map.of("type", "ping"),
                out -> {
                    throw new NoClassDefFoundError("boom");
                });
        awaitUntil(emitter.completed);
        assertThat(emitter.failed.get()).isNotNull();
        assertThat(emitter.failed.get()).isInstanceOf(NoClassDefFoundError.class);
    }

    @Test
    void lineAlwaysTerminatesWithNewline() {
        assertThat(NdjsonStreams.line(Map.of("type", "x"))).endsWith("\n");
    }
}
