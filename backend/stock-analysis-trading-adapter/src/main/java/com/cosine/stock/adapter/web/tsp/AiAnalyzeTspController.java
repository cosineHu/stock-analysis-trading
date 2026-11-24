package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.ai.ModelFactory;
import com.cosine.stock.app.ai.analyze.AiAnalyzeEvents;
import com.cosine.stock.app.ai.analyze.AiAnalyzeExe;
import com.cosine.stock.app.user.executor.UserContextResolver;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

import org.springframework.beans.factory.annotation.Value;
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
                out.accept(NdjsonStreams.line(AiAnalyzeEvents.error("symbol 不能为空")));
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
                out.accept(NdjsonStreams.line(AiAnalyzeEvents.error("symbol 不能为空")));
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



    /**
     * 流泵委托 {@link NdjsonStreams}（M139 Site 2：本类原是 M130 参考实现——
     * 泛化进共享模块后此处仅剩 ping 负载形状与 emitter 测试接缝的下传；
     * failTerminal/心跳/序列化语义由共享模块唯一持有）。
     */
    private ResponseBodyEmitter stream(Consumer<Consumer<String>> handler) {
        users.currentUserIdOrNull();   // 请求线程固化用户上下文（虚拟线程无 SecurityContext）
        return NdjsonStreams.run("ai-analyze-", this::newEmitter,
                AiAnalyzeEvents::ping, handler);
    }

    /**
     * emitter 构造接缝（M130 测试用）：{@code 0L} = 无超时——本仓未配
     * {@code spring.mvc.async.request-timeout}，回落 Tomcat 30s 默认会掐断长对话。
     */
    protected ResponseBodyEmitter newEmitter() {
        return new ResponseBodyEmitter(0L);
    }
}
