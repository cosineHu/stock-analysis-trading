package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.adapter.web.realtime.SseEmitterRegistry;
import com.cosine.stock.app.market.executor.IndexQuoteQryExe;
import com.cosine.stock.app.realtime.IntradayQuotePoller;
import com.cosine.stock.app.realtime.executor.SnapshotCache;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.config.RealtimeProperties;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * TSP 兼容盘中实时端点（票12，api-contract §2.1/§2.3，原生 JSON 无 COLA 包装）：
 * GET  /api/intraday/stream  全局实时 SSE（quotes_updated / 心跳；连接级认证走统一安全链）
 * GET  /api/intraday/status  轮询服务状态
 * POST /api/intraday/refresh 手动触发一轮拉取
 * GET  /api/intraday/indices 指数行情（侧栏指数条轮询；dashboard 票02 后续补齐）
 */
@RestController
@RequestMapping("/api/intraday")
public class IntradayTspController {

    private final SseEmitterRegistry emitters;
    private final IntradayQuotePoller poller;
    private final SnapshotCache cache;
    private final RealtimeProperties properties;
    private final IndexQuoteQryExe indexQuotes;
    private final DataProperties dataProperties;

    public IntradayTspController(SseEmitterRegistry emitters, IntradayQuotePoller poller,
                                 SnapshotCache cache, RealtimeProperties properties,
                                 IndexQuoteQryExe indexQuotes,
                                 DataProperties dataProperties) {
        this.emitters = emitters;
        this.poller = poller;
        this.cache = cache;
        this.properties = properties;
        this.indexQuotes = indexQuotes;
        this.dataProperties = dataProperties;
    }

    /**
     * GET /api/intraday/data-versions：日线/分钟数据版本标识（前端据此失效缓存）。
     *
     * <p>前端 `useDataVersions` 只在**版本变了**时 invalidate 对应查询前缀，所以这里
     * 必须是真会变的量——取对应 parquet 目录的 mtime（秒级），数据一落盘版本就变。
     *
     * <p>目录不存在 → 省略该键而非编造版本号：`versions[kind]` 为 undefined 时
     * 前端不触发失效，正是「没有数据就没有新版本」的正确语义。
     */
    @GetMapping("/data-versions")
    public Map<String, Object> dataVersions() {
        Map<String, Object> versions = new LinkedHashMap<>();
        putVersionIfPresent(versions, "daily", "kline_daily");
        putVersionIfPresent(versions, "minute", "kline_minute");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("versions", versions);
        return body;
    }

    private void putVersionIfPresent(Map<String, Object> out, String kind, String subdirectory) {
        Path dir = Paths.get(dataProperties.getDir(), subdirectory);
        if (!Files.isDirectory(dir)) {
            return;
        }
        try {
            long mtime = Files.getLastModifiedTime(dir).toInstant().getEpochSecond();
            out.put(kind, String.valueOf(mtime));
        } catch (IOException ignored) {
            // 读不到 mtime 就不给该键（同上：不编造）
        }
    }

    /** SSE 握手：未登录在安全过滤链即被 401 拒绝；单用户超并发上限 → 429。 */
    @GetMapping(path = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(Authentication authentication) {
        String username = authentication.getName();
        // 握手（connected 注释 + retry 锚点）由 registry 在锁内完成，避免与心跳/推送交错
        return emitters.register(username)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                        "SSE connection limit exceeded for user " + username));
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("enabled", true);
        body.put("running", poller.isRunning());
        body.put("interval_s", properties.getPoll().getIntervalSec());
        body.put("symbol_count", properties.getPoll().getSymbols().size());
        body.put("quote_age_ms", cache.quoteAgeMs());
        body.put("is_trading_hours", poller.isTradingHoursNow());
        body.put("last_fetch_ms", cache.lastFetchMillis() < 0 ? null : cache.lastFetchMillis());
        body.put("sse_connections", emitters.totalConnections());
        return body;
    }

    @PostMapping("/refresh")
    public Map<String, Object> refresh() {
        int pushed = poller.runOnce().size();
        return Map.of("status", "ok", "quotes", pushed);
    }

    /**
     * GET /api/intraday/indices?symbols=（缺省=核心四只）：指数行情行
     * {rows, count}。本地无指数日K 时价格字段 null（侧栏指数条显示空值不报错）。
     */
    @GetMapping("/indices")
    public Map<String, Object> indices(
            @RequestParam(name = "symbols", required = false) List<String> symbols) {
        List<String> wanted = symbols == null || symbols.isEmpty()
                ? List.copyOf(IndexQuoteQryExe.CORE_INDEX_NAMES.keySet())
                : symbols;
        List<Map<String, Object>> rows = indexQuotes.quotes(wanted);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("rows", rows);
        body.put("count", rows.size());
        return body;
    }
}
