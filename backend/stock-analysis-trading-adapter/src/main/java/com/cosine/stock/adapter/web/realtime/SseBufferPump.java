package com.cosine.stock.adapter.web.realtime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * SSE 事件缓冲泵（架构巡检 C2 归一，2026-09-11）：事件缓冲 → SSE 的唯一骨架——
 * 游标回放 + 轮询拉取 + 心跳 + 终态必达补发。此前研究 Agent
 * （ResearchTspControllerPump）与 mining（MiningTspController#pumpEvents）两份
 * 逐行同构手写，跨端 wire 契约靠注释维持；本类是契约的单一文档面，前端（mobile
 * ResearchPage 等）的重连防御语义全部依此。
 *
 * <p><b>wire 契约</b>（{@code SseBufferPumpWireContractTest} 逐字节锁定，改动须双向同步）：
 * <ol>
 *   <li>默认<b>不发 wire {@code id:} 行</b>——Mining/Guardian 保持全量回放语义；仅明确
 *       启用 wire id 的调用方（Research）将游标写入帧 id；</li>
 *   <li>首帧 {@code :connected} 注释 + {@code retry:3000}；</li>
 *   <li>事件帧 {@code event:<name>} + {@code data:<JSON 对象>}（LinkedHashMap
 *       插入序）；</li>
 *   <li>距上次任何发送超过 heartbeatMillis → {@code :heartbeat} 注释；</li>
 *   <li>终态：{@code Buffer#terminal()} 后，若本次连接未曾发送过终态名事件则补发
 *       {@code terminalReplay()} 帧，随后 {@code complete()} 收流。</li>
 * </ol>
 */
public final class SseBufferPump {

    private static final ObjectMapper JSON = new ObjectMapper();

    private SseBufferPump() {
    }

    /** wire 帧：id 供服务端游标推进；仅 opt-in 调用方会将其写入 SSE wire。 */
    public record Frame(long id, String name, Map<String, Object> data) {
    }

    /** 事件缓冲适配缝：各域把自有缓冲/注册表适配为泵的可读面。 */
    public interface Buffer {

        /** 游标之后的事件帧（泵随帧 id 推进游标）。 */
        List<Frame> from(long cursor) throws Exception;

        /** 缓冲所属 run/会话是否已达终态（终态后 from 不再产出新帧）。 */
        boolean terminal();

        /** 游标越过终态事件时的必达补发帧（契约 ⑤）。 */
        Frame terminalReplay();

        /** 事件名是否终态（发送时标记 terminalSent）。 */
        boolean isTerminalName(String name);
    }

    /**
     * 启动泵（独立虚拟线程；调用方立即返回 emitter）。exception 语义：客户端断开
     * → send 抛错 completeWithError；泵线程被中断 → 静默取消（任务侧继续）。
     */
    public static void pump(SseEmitter emitter, String threadNamePrefix, long cursor,
                            long pollMillis, long heartbeatMillis, Buffer buffer) {
        pump(emitter, threadNamePrefix, cursor, pollMillis, heartbeatMillis, buffer, false);
    }

    /**
     * 启动泵，并可窄范围启用 SSE wire {@code id:}。默认重载保持关闭，避免改变
     * Mining/Guardian 既有 wire 契约；Research 续传显式开启。
     */
    public static void pump(SseEmitter emitter, String threadNamePrefix, long cursor,
                            long pollMillis, long heartbeatMillis, Buffer buffer,
                            boolean emitWireId) {
        Thread.ofVirtual().name(threadNamePrefix, 0).start(() -> {
            long local = cursor;
            long lastSend = System.currentTimeMillis();
            boolean terminalSent = false;
            try {
                synchronized (emitter) {
                    emitter.send(SseEmitter.event().comment("connected").reconnectTime(3000));
                }
                while (true) {
                    for (Frame frame : buffer.from(local)) {
                        local = frame.id();
                        if (buffer.isTerminalName(frame.name())) {
                            terminalSent = true;
                        }
                        send(emitter, frame, emitWireId);
                        lastSend = System.currentTimeMillis();
                    }
                    if (buffer.terminal()) {
                        if (!terminalSent) {
                            // 仅当终态帧确实位于客户端游标之后才补发；cursor 已覆盖终态时
                            // 不重复。回放使用 Buffer 提供的真实终态（含 error 与有效 id）。
                            Frame replay = buffer.terminalReplay();
                            if (replay != null && replay.id() > local) {
                                send(emitter, replay, emitWireId);
                            }
                        }
                        synchronized (emitter) {
                            emitter.complete();
                        }
                        return;
                    }
                    if (System.currentTimeMillis() - lastSend >= heartbeatMillis) {
                        synchronized (emitter) {
                            emitter.send(SseEmitter.event().comment("heartbeat"));
                        }
                        lastSend = System.currentTimeMillis();
                    }
                    TimeUnit.MILLISECONDS.sleep(pollMillis);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();     // 连接方断开：pump 取消（任务继续）
            } catch (Throwable t) {
                // M139 Site 2：此前 catch(Exception)——buffer.from() 等任务侧代码抛
                // Error（NoClassDefFoundError 等）会穿透，pump 线程静默死亡且 emitter
                // 永不 complete，客户端挂在无终态的 SSE 流上（M130 NDJSON 面同族教训）。
                // SSE 契约无 error 帧回填语义（终态帧由 Buffer 侧负责），能做的兜底是
                // completeWithError 至少释放连接 + 日志留痕。
                emitter.completeWithError(t);
            }
        });
    }

    /** 单帧发送 + 收流（会话运行时不可用等一次性错误面，独立虚拟线程）。 */
    public static void sendOnceAndComplete(SseEmitter emitter, String threadNamePrefix,
                                           String name, Map<String, Object> data) {
        Thread.ofVirtual().name(threadNamePrefix, 0).start(() -> {
            try {
                synchronized (emitter) {
                    emitter.send(SseEmitter.event().name(name)
                            .data(writeJson(data), MediaType.APPLICATION_JSON));
                    emitter.complete();
                }
            } catch (Throwable t) {
                // M139 Site 2：收宽到 Throwable（Error 同族教训）——至少释放连接
                emitter.completeWithError(t);
            }
        });
    }

    private static void send(SseEmitter emitter, Frame frame, boolean emitWireId) throws IOException {
        SseEmitter.SseEventBuilder event = SseEmitter.event().name(frame.name());
        if (emitWireId) {
            event.id(Long.toString(frame.id()));
        }
        event.data(writeJson(frame.data()), MediaType.APPLICATION_JSON);
        synchronized (emitter) {
            emitter.send(event);
        }
    }

    /** data 统一手写序列化（插入序保序；不可序列化降级 "{}"——不中断流）。 */
    private static String writeJson(Map<String, Object> data) {
        try {
            return JSON.writeValueAsString(data);
        } catch (JsonProcessingException e) {
            return "{}";
        }
    }
}
