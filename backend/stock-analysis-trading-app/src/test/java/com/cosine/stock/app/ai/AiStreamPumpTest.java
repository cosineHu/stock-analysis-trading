package com.cosine.stock.app.ai;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真流式消费契约锁（M146）：增量必须在流结束**之前**投递，而不是整轮缓冲后
 * 一次性回放（{@code collectList().block(...)} 的旧形态）。
 *
 * <p>锁点用「门闩流」构造：上游发第一块后**等消费方确认已收到**才发第二块——
 * 批达实现永远等不到这个确认，必然超时报错；增量实现则自然放行。这条测试
 * 同时是反证（{@link #batchingPatternLosesIncrementality} 用旧形态跑同一条
 * 门闩流，断言它必然失败），避免将来有人「优化」回缓冲形态而测试照绿。
 */
class AiStreamPumpTest {

    private static ChatResponse text(String value) {
        return ChatResponse.builder()
                .content(List.of(TextBlock.builder().text(value).build()))
                .build();
    }

    private static Flux<ChatResponse> gatedStream(CountDownLatch firstConsumed,
                                                  String second) {
        return Flux.<ChatResponse>create(sink -> {
            sink.next(text("A"));
            try {
                if (!firstConsumed.await(2, TimeUnit.SECONDS)) {
                    sink.error(new IllegalStateException(
                            "batched: 首个增量在流结束前未被消费"));
                    return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                sink.error(e);
                return;
            }
            sink.next(text(second));
            sink.complete();
        }).subscribeOn(Schedulers.boundedElastic());
    }

    @Test
    void deltasArriveBeforeStreamCompletes() {
        CountDownLatch firstConsumed = new CountDownLatch(1);
        List<String> seen = Collections.synchronizedList(new ArrayList<>());

        AiStreamPump.pump(gatedStream(firstConsumed, "B"), Duration.ofSeconds(5), response -> {
            TextBlock block = (TextBlock) response.getContent().get(0);
            seen.add(block.getText());
            firstConsumed.countDown();
        });

        assertThat(seen).containsExactly("A", "B");
    }

    @Test
    void batchingPatternLosesIncrementality() {
        // 反证：同一条门闩流走旧形态（collectList().block）——首块只进缓冲区，
        // 消费方永远拿不到，门闩超时后上游报错
        CountDownLatch neverCountedDown = new CountDownLatch(1);
        assertThatThrownBy(() -> gatedStream(neverCountedDown, "B")
                .collectList()
                .block(Duration.ofSeconds(3)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("batched");
    }

    @Test
    void timeoutTruncatesWhileKeepingReceivedDeltas() {
        List<String> seen = new ArrayList<>();
        Flux<ChatResponse> neverEnds = Flux.concat(Flux.just(text("A")), Flux.never());

        AiStreamPump.pump(neverEnds, Duration.ofMillis(150), response ->
                seen.add(((TextBlock) response.getContent().get(0)).getText()));

        // 超时是「停止收听」：已收到的增量保留，不抛错（空正文由调用方报错）
        assertThat(seen).containsExactly("A");
    }

    @Test
    void midStreamErrorPropagates() {
        Flux<ChatResponse> fails = Flux.concat(Flux.just(text("A")),
                Flux.error(new IllegalStateException("boom")));

        assertThatThrownBy(() -> AiStreamPump.pump(fails, Duration.ofSeconds(2), r -> { }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("boom");
    }

    @Test
    void nullStreamIsNoOp() {
        List<String> seen = new ArrayList<>();
        AiStreamPump.pump(null, Duration.ofSeconds(1), r -> seen.add("x"));
        assertThat(seen).isEmpty();
    }
}
