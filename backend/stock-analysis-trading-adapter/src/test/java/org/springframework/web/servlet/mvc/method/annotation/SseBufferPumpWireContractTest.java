package org.springframework.web.servlet.mvc.method.annotation;

import com.cosine.stock.adapter.web.realtime.SseBufferPump;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SseBufferPump wire 契约测试（架构巡检 C2）。置于 Spring 同名包：ResponseBodyEmitter
 * 的 Handler/initialize 为包私有，同名包测试类可驱动<b>真实序列化链</b>（initialize →
 * handler.send(DataWithSentEvent 集)），而非反射或接缝替身。
 *
 * <p>本测试是泵 wire 契约的机器可读形态——mobile ResearchPage/AlertsPage 的重连
 * 防御语义（不发 id: 行、重连全量回放、合成 done 忽略、心跳保活）全部依赖它，
 * 任何变更须双向同步（后端泵 + 前端消费）。
 */
class SseBufferPumpWireContractTest {

    /** 真实序列化链捕获：handler.send 分片（name 行/data 行/注释行分立）写进 wire。 */
    static class CapturingEmitter extends SseEmitter {

        final StringBuilder wire = new StringBuilder();
        volatile boolean completed;
        volatile Throwable error;
        boolean failSend;

        CapturingEmitter() {
            super(0L);
            try {
                initialize(new Handler() {
                @Override
                public void send(Object data, MediaType mediaType) {
                    append(data);
                }

                @Override
                public void send(Set<DataWithMediaType> items) {
                    for (DataWithMediaType item : items) {
                        append(item.getData());
                    }
                }

                @Override
                public void complete() {
                    completed = true;
                }

                @Override
                public void completeWithError(Throwable failure) {
                    error = failure;
                }

                @Override
                public void onTimeout(Runnable callback) {
                }

                @Override
                public void onError(Consumer<Throwable> callback) {
                }

                @Override
                public void onCompletion(Runnable callback) {
                }

                private void append(Object data) {
                    if (failSend) {
                        throw new IllegalStateException(new IOException("broken pipe"));
                    }
                    wire.append(String.valueOf(data));
                }
            });
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** 可脚本化缓冲：帧集/终态翻转/补发计数。 */
    static class FakeBuffer implements SseBufferPump.Buffer {

        final List<SseBufferPump.Frame> frames;
        final Predicate<String> terminalNames;
        volatile boolean terminal;
        int replays;

        FakeBuffer(List<SseBufferPump.Frame> frames, Predicate<String> terminalNames) {
            this.frames = frames;
            this.terminalNames = terminalNames;
        }

        @Override
        public List<SseBufferPump.Frame> from(long cursor) {
            return frames.stream().filter(f -> f.id() > cursor).toList();
        }

        @Override
        public boolean terminal() {
            return terminal;
        }

        @Override
        public SseBufferPump.Frame terminalReplay() {
            replays++;
            return new SseBufferPump.Frame(1, "done", Map.of("replayed", true));
        }

        @Override
        public boolean isTerminalName(String name) {
            return terminalNames.test(name);
        }
    }

    static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("condition not met within 3s");
            }
            Thread.sleep(10);
        }
    }

    @Test
    void wireCarriesConnectedRetryEventsAndNeverIdLines() throws Exception {
        CapturingEmitter emitter = new CapturingEmitter();
        FakeBuffer buffer = new FakeBuffer(List.of(
                new SseBufferPump.Frame(1, "delta", Map.of("text", "你好")),
                new SseBufferPump.Frame(2, "done", Map.of("turn", 1))),
                n -> n.equals("done") || n.equals("error"));
        buffer.terminal = true;

        SseBufferPump.pump(emitter, "test-pump-", 0, 10, 15_000, buffer);
        await(() -> emitter.completed);

        String wire = emitter.wire.toString();
        assertThat(wire).startsWith(":connected\nretry:3000\n");
        assertThat(wire).contains("event:delta\n");
        assertThat(wire).contains("data:{\"text\":\"你好\"}\n\n");
        assertThat(wire).contains("event:done\n");
        assertThat(wire).as("契约①：不发 wire id: 行").doesNotContain("id:");
        assertThat(wire).as("终态名真实发送 → 不补发").doesNotContain("\"replayed\":true");
        assertThat(buffer.replays).isZero();
        assertThat(emitter.completed).isTrue();
        assertThat(emitter.error).isNull();
    }

    @Test
    void cursorPassedTerminalSendsReplayFrame() throws Exception {
        CapturingEmitter emitter = new CapturingEmitter();
        FakeBuffer buffer = new FakeBuffer(List.of(), n -> n.equals("done"));
        buffer.terminal = true;

        SseBufferPump.pump(emitter, "test-pump-", 0, 10, 15_000, buffer);
        await(() -> emitter.completed);

        assertThat(emitter.wire.toString())
                .contains("event:done\n").contains("data:{\"replayed\":true}\n\n");
        assertThat(buffer.replays).isEqualTo(1);
        assertThat(emitter.completed).isTrue();
    }

    @Test
    void optInWireIdsAreEmittedWithoutChangingDefaultContract() throws Exception {
        CapturingEmitter emitter = new CapturingEmitter();
        FakeBuffer buffer = new FakeBuffer(List.of(
                new SseBufferPump.Frame(7, "delta", Map.of("text", "x")),
                new SseBufferPump.Frame(8, "error", Map.of("message", "failed"))),
                n -> n.equals("done") || n.equals("error"));
        buffer.terminal = true;

        SseBufferPump.pump(emitter, "test-pump-", 0, 10, 15_000, buffer, true);
        await(() -> emitter.completed);

        assertThat(emitter.wire.toString()).contains("event:delta\nid:7\n")
                .contains("event:error\nid:8\n");
        assertThat(emitter.wire.toString()).doesNotContain("event:done\n")
                .doesNotContain("replayed");
        assertThat(buffer.replays).isZero();
    }

    @Test
    void terminalReplayUsesValidIdAndDoesNotReplayWhenCursorAlreadyAtTerminal() throws Exception {
        CapturingEmitter emitter = new CapturingEmitter();
        FakeBuffer buffer = new FakeBuffer(List.of(), n -> n.equals("error")) {
            @Override
            public SseBufferPump.Frame terminalReplay() {
                replays++;
                return new SseBufferPump.Frame(12, "error", Map.of("message", "failed"));
            }
        };
        buffer.terminal = true;

        SseBufferPump.pump(emitter, "test-pump-", 11, 10, 15_000, buffer, true);
        await(() -> emitter.completed);
        assertThat(emitter.wire.toString()).contains("event:error\nid:12\n")
                .doesNotContain("event:done\n");
        assertThat(buffer.replays).isEqualTo(1);

        CapturingEmitter alreadyAtTerminal = new CapturingEmitter();
        SseBufferPump.pump(alreadyAtTerminal, "test-pump-", 12, 10, 15_000, buffer, true);
        await(() -> alreadyAtTerminal.completed);
        assertThat(alreadyAtTerminal.wire.toString()).doesNotContain("event:error\n");

        CapturingEmitter beyondTerminal = new CapturingEmitter();
        SseBufferPump.pump(beyondTerminal, "test-pump-", 13, 10, 15_000, buffer, true);
        await(() -> beyondTerminal.completed);
        assertThat(beyondTerminal.wire.toString()).doesNotContain("event:error\n");
        assertThat(buffer.replays).isEqualTo(3);
    }

    @Test
    void heartbeatEmittedWhenIdleBeyondInterval() throws Exception {
        CapturingEmitter emitter = new CapturingEmitter();
        FakeBuffer buffer = new FakeBuffer(List.of(), n -> false);

        SseBufferPump.pump(emitter, "test-pump-", 0, 10, 40, buffer);
        Thread.sleep(150);          // 静默超过心跳间隔（40ms）
        buffer.terminal = true;
        await(() -> emitter.completed);

        assertThat(emitter.wire.toString()).as("契约④：空闲超限发心跳").contains(":heartbeat\n");
        assertThat(buffer.replays).as("无终态名事件 → 补发兜底").isEqualTo(1);
    }

    @Test
    void sendOnceAndCompleteWritesSingleFrame() throws Exception {
        CapturingEmitter emitter = new CapturingEmitter();

        SseBufferPump.sendOnceAndComplete(emitter, "test-once-", "error",
                Map.of("message", "运行时不可用"));
        await(() -> emitter.completed);

        assertThat(emitter.wire.toString())
                .contains("event:error\n").contains("运行时不可用");
        assertThat(emitter.completed).isTrue();
    }

    @Test
    void clientDisconnectSurfacesAsHandlerFailure() throws Exception {
        CapturingEmitter emitter = new CapturingEmitter();
        emitter.failSend = true;
        FakeBuffer buffer = new FakeBuffer(List.of(
                new SseBufferPump.Frame(1, "delta", Map.of("x", 1))), n -> false);

        SseBufferPump.pump(emitter, "test-pump-", 0, 10, 15_000, buffer);
        await(() -> emitter.error != null);

        assertThat(emitter.error).isNotNull();
    }
}
