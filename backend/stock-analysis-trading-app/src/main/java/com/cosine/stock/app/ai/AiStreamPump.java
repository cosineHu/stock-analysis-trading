package com.cosine.stock.app.ai;

import io.agentscope.core.model.ChatResponse;

import java.time.Duration;
import java.util.function.Consumer;

import reactor.core.publisher.Flux;

/**
 * AI 流式消费单点（M146）：逐 chunk 回调（真流式），超时按「停止收听」截断。
 *
 * <p>取代 {@code model.stream(...).collectList().block(d)}——后者把整轮生成先
 * 缓冲到内存再逐块回放，前端在生成**完全结束后**才收到第一段文字（接口承诺
 * 增量、实现批达）。本类直接迭代流，回调在事件到达时即触发：SSE 首字时延
 * 从「整轮生成时长」降到「首个 token」。
 *
 * <p>超时语义：{@code take(d)} 到期即正常结束——已收到的增量已经推给前端，
 * 剩余部分不再等（上游同口径：流式面超时是「截断」而非「失败」；空正文仍由
 * 调用方按「AI 未返回正文」报错）。
 *
 * <p>线程：阻塞迭代（调用方通常在虚拟线程/异步发射线程上），生产者线程负责
 * 投递，回调在其上执行——调用方的 {@code out} 须是线程安全的顺序写（SSE
 * emitter 的 send 即此语义）。
 */
public final class AiStreamPump {

    private AiStreamPump() {
    }

    /**
     * 消费整条流（阻塞至完成/超时/错误）：每收到一个 {@link ChatResponse} 回调一次。
     *
     * @param stream     模型流（null 视为空流）
     * @param timeout    收听上限（null = 不限）
     * @param onResponse 单块回调（异常会随流中断上抛，与 {@code block()} 同口径）
     */
    public static void pump(Flux<ChatResponse> stream, Duration timeout,
                            Consumer<ChatResponse> onResponse) {
        if (stream == null) {
            return;
        }
        Flux<ChatResponse> bounded = timeout == null ? stream : stream.take(timeout);
        for (ChatResponse response : bounded.toIterable()) {
            if (response != null) {
                onResponse.accept(response);
            }
        }
    }
}
