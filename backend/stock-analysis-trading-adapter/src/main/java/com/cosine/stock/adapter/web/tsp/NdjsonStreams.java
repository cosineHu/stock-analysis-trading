package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.client.util.SafeEcho;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;

/**
 * NDJSON 流泵（M139 Site 2，七控制器共享的深模块）：把「meta → 事件* → done|error」
 * 流协议的实现细节收进一个接缝——emitter 构造（0L 无超时）、虚拟线程执行、ping
 * 心跳、行序列化（\n 终止符）、<b>兜底终态</b>（M130：Error 逃逸 catch(Exception)
 * 时客户端只收 ping 干等到超时——终态是协议的一部分，必须先回填 error 事件再
 * complete）。
 *
 * <p>消费面形态（调用方只需提供）：
 * <ol>
 *   <li>{@code emitterFactory}——测试接缝：生产 {@code ResponseBodyEmitter(0L)}，
 *       测试用可捕获 emitter 替换（M130 AiAnalyzeStreamTerminalTest 先例）；</li>
 *   <li>{@code handler}——收一个 {@code out} 消费者，写完业务事件即返回；
 *       抛出<b>任何</b> Throwable（含 Error）由本模块兜底终态；</li>
 *   <li>{@code pingPayload}——心跳行负载（各控制器形状不同，给工厂不给实例）。</li>
 * </ol>
 *
 * <p>域先例：AiAnalyzeTspController.stream（M130 参考实现，本模块即其泛化——
 * 语义逐行同源）。回测 SSE 泵（SseBufferPump）是另一协议（缓冲+游标回放），
 * 不在本模块范围。
 */
public final class NdjsonStreams {

    /** 心跳间隔：空闲 15s 一拍（AiAnalyzeTspController.PING_INTERVAL_MS 同值）。 */
    static final long PING_INTERVAL_MS = 15_000;

    private static final ObjectMapper JSON = new ObjectMapper();

    private NdjsonStreams() {
    }

    /**
     * 启动一条流。请求线程调用；业务体在命名虚拟线程上执行。
     *
     * @param name             虚拟线程名前缀（日志定位用）
     * @param emitterFactory   emitter 构造接缝（生产 = 0L 无超时；测试可注入捕获桩）
     * @param pingPayload      心跳事件负载工厂（每拍现造，不给共享实例）
     * @param handler          业务体：{@code out} 收 NDJSON 行（已带 \n）；
     *                         抛 Throwable 一律兜底终态
     * @return 已启动的 emitter（调用方原样作为响应体返回）
     */
    public static ResponseBodyEmitter run(String name,
                                          java.util.function.Supplier<ResponseBodyEmitter> emitterFactory,
                                          java.util.function.Supplier<Map<String, Object>> pingPayload,
                                          Consumer<Consumer<String>> handler) {
        ResponseBodyEmitter emitter = emitterFactory.get();
        AtomicLong lastEmit = new AtomicLong(System.currentTimeMillis());
        AtomicBoolean finished = new AtomicBoolean();
        emitter.onCompletion(() -> finished.set(true));
        emitter.onError(e -> finished.set(true));
        Thread.ofVirtual().name(name).start(() -> {
            Consumer<String> out = line -> {
                synchronized (emitter) {
                    try {
                        emitter.send(line, MediaType.APPLICATION_NDJSON);
                    } catch (Exception e) {
                        throw new IllegalStateException("emit failed", e);
                    }
                }
                lastEmit.set(System.currentTimeMillis());
            };
            try {
                // ping 心跳线程：done/error 后 emitter complete → finished 翻转 → 循环退出
                Thread.ofVirtual().start(() -> {
                    while (!finished.get()) {
                        if (System.currentTimeMillis() - lastEmit.get() > PING_INTERVAL_MS) {
                            try {
                                out.accept(line(pingPayload.get()));
                            } catch (Exception ignored) {
                                return;
                            }
                        }
                        try {
                            Thread.sleep(1_000);
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                });
                handler.accept(out);
                emitter.complete();
            } catch (IllegalStateException e) {
                // out 的「emit failed」包装：回填的是底层发送异常（emitter 已破损），
                // 客户端侧等价于断连——退化为 completeWithError 释放连接。
                emitter.completeWithError(e.getCause() != null ? e.getCause() : e);
            } catch (Throwable t) {
                // M130：catch(Exception) 会让 Error（NoClassDefFoundError 等）穿透——
                // emitter 永不 complete，客户端只收 ping 干等到自身超时。响应已提交时
                // completeWithError 也不够（流被硬截断），必须先回填 error 事件再
                // complete——终态是协议的一部分。
                failTerminal(out, emitter, t);
            }
        });
        return emitter;
    }

    /**
     * 兜底终态：尽力回填 {@code error} 事件再 complete；error 行写失败
     * （emitter 已破损/客户端已断）退化为 completeWithError 至少释放连接。
     */
    static void failTerminal(Consumer<String> out, ResponseBodyEmitter emitter, Throwable t) {
        String detail = t.getMessage() == null ? t.toString() : t.getMessage();
        try {
            out.accept(line(Map.of("type", "error",
                    "message", SafeEcho.sanitize(detail))));
            emitter.complete();
        } catch (Exception e) {
            emitter.completeWithError(t);
        }
    }

    /** NDJSON 行：必须带 \n 终止符——缺换行会让多事件拼成一行，前端按 \n 切行即解析失败。 */
    public static String line(Map<String, Object> event) {
        try {
            return JSON.writeValueAsString(event) + "\n";
        } catch (Exception e) {
            throw new IllegalStateException("json serialize failed", e);
        }
    }
}
