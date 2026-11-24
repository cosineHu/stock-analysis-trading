package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.ai.ModelFactory;
import com.cosine.stock.app.ai.analyze.AiAnalyzeEvents;
import com.cosine.stock.app.ai.analyze.AiAnalyzeExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.util.SafeEcho;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;

/**
 * AI 按需分析三连（.scratch/ai-analyze/；撤 AI-ANALYZE-501 ×3）：
 * NDJSON 流（application/x-ndjson + X-Accel-Buffering: no），事件协议
 * meta → delta* → done | error（error 终态无 done），空闲 15s ping。
 * 永远 HTTP 200——错误走 error 事件（前端逐行解析按 type 分支）。
 * {@code ResponseBodyEmitter(0L)}（无超时——长对话不被 Tomcat 30s 掐断，
 * AssistantTspController 先例）；虚拟线程执行 + SecurityContext 固化
 * （userId 在请求线程先取——AGENTS.md 虚拟线程无上下文纪律）。
 */
@RestController
public class AiAnalyzeTspController {

    private static final long PING_INTERVAL_MS = 15_000;

    private final UserContextResolver users;
    private final AiAnalyzeExe analyzeExe;
    private final ModelFactory modelFactory;
    private final String aiApiKey;
    private final String aiBaseUrl;
    private final String aiModelName;

    public AiAnalyzeTspController(UserContextResolver users, AiAnalyzeExe analyzeExe,
                                  ModelFactory modelFactory,
                                  @Value("${AI_API_KEY:}") String aiApiKey,
                                  @Value("${AI_BASE_URL:}") String aiBaseUrl,
                                  @Value("${AI_MODEL_NAME:}") String aiModelName) {
        this.users = users;
        this.analyzeExe = analyzeExe;
        this.modelFactory = modelFactory;
        this.aiApiKey = aiApiKey;
        this.aiBaseUrl = aiBaseUrl;
        this.aiModelName = aiModelName;
    }

    @PostMapping(value = "/api/financials/analyze", produces = "application/x-ndjson")
    public ResponseEntity<ResponseBodyEmitter> financialAnalyze(
            @RequestBody(required = false) Map<String, Object> body) {
        String symbol = body == null || body.get("symbol") == null ? "" : String.valueOf(body.get("symbol")).trim();
        String focus = body == null || body.get("focus") == null ? "" : String.valueOf(body.get("focus"));
        return ResponseEntity.ok(stream(out -> {
            if (symbol.isEmpty()) {
                out.accept(line(AiAnalyzeEvents.error("symbol 不能为空")));
                return;
            }
            analyzeExe.streamFinancialAnalysis(symbol, focus, out);
        }));
    }

    @PostMapping(value = "/api/stock-analysis/analyze", produces = "application/x-ndjson")
    public ResponseEntity<ResponseBodyEmitter> stockAnalyze(
            @RequestBody(required = false) Map<String, Object> body) {
        String symbol = body == null || body.get("symbol") == null ? "" : String.valueOf(body.get("symbol")).trim();
        String focus = body == null || body.get("focus") == null ? "" : String.valueOf(body.get("focus"));
        return ResponseEntity.ok(stream(out -> {
            if (symbol.isEmpty()) {
                out.accept(line(AiAnalyzeEvents.error("symbol 不能为空")));
                return;
            }
            analyzeExe.streamStockAnalysis(symbol, focus, out);
        }));
    }

    @PostMapping(value = "/api/market-recap/analyze", produces = "application/x-ndjson")
    public ResponseEntity<ResponseBodyEmitter> recapAnalyze(
            @RequestBody(required = false) Map<String, Object> body) {
        String asOf = body == null || body.get("as_of") == null ? null : String.valueOf(body.get("as_of"));
        String focus = body == null || body.get("focus") == null ? "" : String.valueOf(body.get("focus"));
        return ResponseEntity.ok(stream(out -> analyzeExe.streamRecapAnalysis(asOf, focus, out)));
    }

    /** POST /api/market-recap/premarket：盘前简报（M74——隔夜外盘+昨日 A 股+今日窗口，投资科学盘前日报吸收件）。 */
    @PostMapping(value = "/api/market-recap/premarket", produces = "application/x-ndjson")
    public ResponseEntity<ResponseBodyEmitter> premarketAnalyze(
            @RequestBody(required = false) Map<String, Object> body) {
        String focus = body == null || body.get("focus") == null ? "" : String.valueOf(body.get("focus"));
        return ResponseEntity.ok(stream(out -> analyzeExe.streamPremarketAnalysis(focus, out)));
    }

    /** POST /api/market-recap/midday：午盘简报（M76——盘中指数+板块资金流两侧+今日窗口，M74 同族第六条流）。 */
    @PostMapping(value = "/api/market-recap/midday", produces = "application/x-ndjson")
    public ResponseEntity<ResponseBodyEmitter> middayAnalyze(
            @RequestBody(required = false) Map<String, Object> body) {
        String focus = body == null || body.get("focus") == null ? "" : String.valueOf(body.get("focus"));
        return ResponseEntity.ok(stream(out -> analyzeExe.streamMiddayAnalysis(focus, out)));
    }

    /** POST /api/rps/rotation-analyze：AI 维度轮动分析（RPS-501 撤面）。 */
    @PostMapping(value = "/api/rps/rotation-analyze", produces = "application/x-ndjson")
    public ResponseEntity<ResponseBodyEmitter> rpsRotationAnalyze(
            @RequestBody(required = false) Map<String, Object> body) {
        Integer days = body != null && body.get("days") instanceof Number n ? n.intValue() : null;
        Integer level = body != null && body.get("level") instanceof Number n ? n.intValue() : null;
        String kind = body != null && body.get("kind") != null
                ? String.valueOf(body.get("kind")) : "concept";
        String focus = body == null || body.get("focus") == null ? "" : String.valueOf(body.get("focus"));
        return ResponseEntity.ok(stream(out ->
                analyzeExe.streamRotationAnalysis(days, kind, level, focus, out)));
    }



    private ResponseBodyEmitter stream(
            Consumer<Consumer<String>> handler) {
        ResponseBodyEmitter emitter = newEmitter();
        users.currentUserIdOrNull();   // 请求线程固化用户上下文（虚拟线程无 SecurityContext）
        AtomicLong lastEmit = new AtomicLong(System.currentTimeMillis());
        AtomicBoolean finished = new AtomicBoolean();
        emitter.onCompletion(() -> finished.set(true));
        emitter.onError(e -> finished.set(true));
        Thread.ofVirtual().name("ai-analyze-").start(() -> {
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
                // ping 心跳线程：done/error 后 emitter complete → 循环退出
                Thread.ofVirtual().start(() -> {
                    while (!finished.get()) {
                        if (System.currentTimeMillis() - lastEmit.get() > PING_INTERVAL_MS) {
                            try {
                                out.accept(line(AiAnalyzeEvents.ping()));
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
                // AI 未配置 → error 事件（上游 RuntimeError 文案同形），永不 4xx
                if (!modelFactory.isConfigured(aiApiKey, aiBaseUrl, aiModelName)) {
                    out.accept(line(AiAnalyzeEvents.error("AI API Key 未配置, 请在设置页配置")));
                    emitter.complete();
                    return;
                }
                handler.accept(out);
                emitter.complete();
            } catch (IllegalStateException e) {
                emitter.completeWithError(e.getCause() != null ? e.getCause() : e);
            } catch (Throwable t) {
                // M130：此前是 `catch (Exception)`——虚拟线程里抛 **Error**
                // （NoClassDefFoundError / OutOfMemoryError / StackOverflowError 等）
                // 会穿透这个 catch，emitter 永不 complete。客户端于是只收到 ping 心跳、
                // 等不到 error/done 终态，UI 一直转圈到自身超时。
                // 实证：`app.paper.PaperRules` 缺类时 streamStockAnalysis 抛
                // NoClassDefFoundError，客户端 400s 内只拿到 meta + 18 个 ping。
                // 对 NDJSON 面，completeWithError 也不够（响应已提交，客户端只看到
                // 流被截断），必须**先回填 error 事件**再 complete——终态是协议的一部分。
                failTerminal(out, emitter, t);
            }
        });
        return emitter;
    }

    /**
     * emitter 构造接缝（M130 测试用）：{@code 0L} = 无超时——本仓未配
     * {@code spring.mvc.async.request-timeout}，回落 Tomcat 30s 默认会掐断长对话。
     */
    protected ResponseBodyEmitter newEmitter() {
        return new ResponseBodyEmitter(0L);
    }

    /**
     * 兜底终态：尽力回填 {@code error} 事件再 complete（M130）。
     *
     * <p>分两步而非直接 {@code completeWithError}：NDJSON 消费者按「收到 error 或 done」
     * 判定结束，流被硬截断时前端只能靠超时兜底（那是几十秒的空转）。error 事件写失败
     * （emitter 已破损/客户端已断）则退化为 completeWithError，至少释放连接。
     */
    private void failTerminal(Consumer<String> out, ResponseBodyEmitter emitter, Throwable t) {
        String detail = t.getMessage() == null ? t.toString() : t.getMessage();
        try {
            out.accept(line(AiAnalyzeEvents.error("AI 分析中断: " + SafeEcho.sanitize(detail))));
            emitter.complete();
        } catch (Exception e) {
            emitter.completeWithError(t);
        }
    }

    /** NDJSON 行：必须带 \n 终止符（同 AssistantEvents 事件行口径）——缺换行会让
     * 多事件拼成一行，前端按 \n 切行即解析失败（CI 实测于 strategies/build/stream）。 */
    private static String line(Map<String, Object> event) {
        try {
            return new ObjectMapper().writeValueAsString(event) + "\n";
        } catch (Exception e) {
            throw new IllegalStateException("json serialize failed", e);
        }
    }
}
