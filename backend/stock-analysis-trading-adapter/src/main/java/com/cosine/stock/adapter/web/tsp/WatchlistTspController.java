package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.watchlist.WatchlistEnrichedQryExe;
import com.cosine.stock.app.watchlist.WatchlistExe;
import com.cosine.stock.app.watchlist.WatchlistPrepareExe;
import com.cosine.stock.app.watchlist.WatchlistQuoteQryExe;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TSP 兼容 watchlist 端点族（票 M3-01，ADR-0006 原生 JSON、无 COLA 包装；
 * 语义逐条镜像 TSP app/api/watchlist.py + services/watchlist.py，port-trace 同票登记）。
 * 路径/参数保持 TSP 蛇形；响应形状见 docs/api-contract §2.4（全族逐一 S1）：
 * <pre>
 * GET    /api/watchlist                                  → {symbols:[…]}
 * POST   /api/watchlist            体 {symbol,note,group_id}          → {symbols:[…]}
 * DELETE /api/watchlist（清空）                                       → {removed:n}
 * POST   /api/watchlist/batch      体 {symbols,note,group_id,group_ids} → {symbols:[…],added:n}
 * DELETE /api/watchlist/{symbol}                                     → {symbols:[…]}
 * POST   /api/watchlist/{symbol}/top                                 → {symbols:[…]}
 * PUT    /api/watchlist/{symbol}/group  体 {group_id|null}            → {symbols:[…]}
 * PUT    /api/watchlist/{symbol}/position  体 {position}               → {symbols:[…]}
 * GET    /api/watchlist/groups                                       → {groups:[…]}
 * POST   /api/watchlist/groups     体 {name,color}                   → {groups:[…],group:{…}}
 * PUT    /api/watchlist/groups/reorder  体 {ordered_ids}              → {groups:[…]}
 * PUT    /api/watchlist/groups/{groupId}  体 {name,color}             → {groups:[…]}
 * DELETE /api/watchlist/groups/{groupId}                             → {groups:[…],symbols:[…]}
 * POST   /api/watchlist/groups/{groupId}/clear                       → {symbols:[…]}
 * POST   /api/watchlist/groups/{groupId}/members/{symbol}            → {symbols:[…]}
 * DELETE /api/watchlist/groups/{groupId}/members/{symbol}            → {symbols:[…]}
 * POST   /api/watchlist/groups/{groupId}/transfer 体 {target_group_id,symbols,action} → {symbols:[…],changed}
 * GET    /api/watchlist/quotes                                       → {quotes:[…]}
 * GET    /api/watchlist/enriched?ext_columns?                        → {rows,as_of,elapsed_ms}
 * </pre>
 *
 * <p>鉴权走统一 Spring Security 会话链（未登录 401）；数据按当前登录用户隔离。
 * ocr-status/import-image/import-csv/import-codes（§2.4 [M6+]）不在本票范围。
 */
@RestController
@RequestMapping("/api/watchlist")
public class WatchlistTspController {

    private final WatchlistExe watchlistExe;
    private final WatchlistQuoteQryExe quoteQryExe;
    private final WatchlistEnrichedQryExe enrichedQryExe;
    private final WatchlistPrepareExe prepareExe;
    private final com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository instruments;

    public WatchlistTspController(WatchlistExe watchlistExe,
                                  WatchlistQuoteQryExe quoteQryExe,
                                  WatchlistEnrichedQryExe enrichedQryExe,
                                  WatchlistPrepareExe prepareExe,
                                  com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository instruments) {
        this.watchlistExe = watchlistExe;
        this.quoteQryExe = quoteQryExe;
        this.enrichedQryExe = enrichedQryExe;
        this.prepareExe = prepareExe;
        this.instruments = instruments;
    }

    // -------------------------------------------- 候选导入（§2.4 [M6+]）

    /**
     * POST /api/watchlist/import-codes：从粘贴的代码识别候选（**不自动写入自选**）。
     *
     * <p>上游语义：解析出候选清单交前端确认，确认后才走 {@code /batch} 写入。
     * 所以识别不出的代码<b>不报错、只标 {@code matched:false}</b>——报错会让
     * 「粘贴一段里有一两个错的代码」整个失败。
     *
     * <p>匹配口径：6 位数字按 {@code code} 列匹配；带后缀的 {@code 600000.SH} 按
     * {@code symbol} 精确匹配。都走 instruments 本地目录，不编造名称。
     */
    @PostMapping("/import-codes")
    public Map<String, Object> importCodes(@RequestBody(required = false) Map<String, Object> body) {
        String text = body == null ? "" : String.valueOf(body.getOrDefault("text", ""));
        if (text.isBlank()) {
            throw new BizException("WL-IMPORT-400", "请输入要导入的股票代码");
        }
        java.util.LinkedHashSet<String> codes = new java.util.LinkedHashSet<>();
        for (String raw : text.split("[\\s,，;；、|]+")) {
            String token = raw.trim();
            if (!token.isEmpty()) {
                codes.add(token);
            }
        }
        if (codes.isEmpty()) {
            throw new BizException("WL-IMPORT-400", "未识别到股票代码");
        }

        var all = instruments.all();
        Map<String, com.cosine.stock.infrastructure.storage.market
                .ParquetInstrumentsRepository.InstrumentRow> byCode = new LinkedHashMap<>();
        for (var row : all.values()) {
            if (row.code() != null && !row.code().isBlank()) {
                byCode.putIfAbsent(row.code(), row);
            }
        }
        java.util.Set<String> existing = new java.util.LinkedHashSet<>();
        for (Map<String, Object> entry : watchlistExe.listEntries()) {
            existing.add(String.valueOf(entry.get("symbol")));
        }

        List<Map<String, Object>> candidates = new ArrayList<>();
        int matched = 0;
        for (String code : codes) {
            var row = code.contains(".") ? all.get(code) : byCode.get(code);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("code", code);
            item.put("symbol", row == null ? null : row.symbol());
            item.put("name", row == null ? null : row.name());
            item.put("matched", row != null);
            item.put("already_in_watchlist", row != null && existing.contains(row.symbol()));
            if (row != null) {
                matched++;
            }
            candidates.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "local_instruments");
        out.put("codes", new ArrayList<>(codes));
        out.put("candidates", candidates);
        out.put("matched_count", matched);
        out.put("unmatched_count", candidates.size() - matched);
        return out;
    }

    /**
     * GET /api/watchlist/ocr-status：截图识别能力探测 → 恒不可用。
     *
     * <p>前端据此隐藏「从截图导入」入口。谎报可用再让上传失败更糟。
     */
    @GetMapping("/ocr-status")
    public Map<String, Object> ocrStatus() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("provider", "none");
        body.put("available", false);
        return body;
    }

    /**
     * POST /import-csv：CSV/TXT 上传解析真做（撤 WL-IMPORT-501 的 CSV 半边；
     * 上游 watchlist.py:283-312 + services/watchlist_csv.py 逐条对偶）：
     *
     * <ul>
     *   <li>multipart 单字段 {@code file}；content-type 或文件名须 CSV/TXT
     *       （否则 400「仅支持 CSV / TXT 文件」）；5MB 上限；空文件 400；</li>
     *   <li>解码 UTF-8(-sig) → GB18030 回退（失败 400「无法识别文件编码…」）；</li>
     *   <li>分隔符自动检测（首非空行 Tab 多于逗号 → Tab）；每格提取全部 6 位码
     *       {@code (?<!\d)(\d{6})(?!\d)}（避开金额/量等数字串）；名称候选 =
     *       首个 ≥2 个 CJK 字符的非码格；</li>
     *   <li>逐行取首个匹配 instruments 的码，否则名称反查；无码无名行（表头）
     *       丢弃；匹配后按 symbol 去重、未匹配按原码去重（出现序）；</li>
     *   <li>响应与 import-codes 同构（provider="csv"），<b>不写自选</b>——
     *       前端确认后走 /batch 提交；无任何候选 → 400「文件中未识别到股票代码或名称」。</li>
     * </ul>
     */
    @PostMapping(value = "/import-csv",
            consumes = org.springframework.http.MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> importCsv(
            @org.springframework.web.bind.annotation.RequestParam("file")
            org.springframework.web.multipart.MultipartFile file) throws java.io.IOException {
        String filename = file.getOriginalFilename() == null ? "" : file.getOriginalFilename();
        String contentType = file.getContentType() == null ? "" : file.getContentType();
        boolean typeOk = contentType.startsWith("text/csv") || contentType.startsWith("text/plain")
                || contentType.startsWith("application/csv")
                || filename.toLowerCase().endsWith(".csv") || filename.toLowerCase().endsWith(".txt");
        if (!typeOk) {
            throw new BizException("WL-IMPORT-400", "仅支持 CSV / TXT 文件");
        }
        if (file.getSize() > 5L * 1024 * 1024) {
            throw new BizException("WL-IMPORT-400", "文件过大（上限 5MB）");
        }
        byte[] raw = file.getBytes();
        if (raw.length == 0) {
            throw new BizException("WL-IMPORT-400", "空文件");
        }
        String text = decode(raw);
        List<Map<String, Object>> candidates = parseCsvCandidates(text);
        if (candidates.isEmpty()) {
            throw new BizException("WL-IMPORT-400", "文件中未识别到股票代码或名称");
        }
        long matched = candidates.stream().filter(c -> Boolean.TRUE.equals(c.get("matched"))).count();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "csv");
        out.put("codes", candidates.stream()
                .map(c -> String.valueOf(c.get("code"))).toList());
        out.put("candidates", candidates);
        out.put("matched_count", matched);
        out.put("unmatched_count", candidates.size() - matched);
        return out;
    }

    /** UTF-8(-sig) → GB18030 回退（上游 watchlist_csv.py:27,48-58 同链）。 */
    private static String decode(byte[] raw) {
        for (String charset : new String[]{"UTF-8", "GB18030"}) {
            try {
                String text = new String(raw, java.nio.charset.Charset.forName(charset));
                if (text.startsWith("\uFEFF")) {
                    text = text.substring(1);
                }
                if (charset.equals("UTF-8") && text.contains("\uFFFD")) {
                    continue;   // UTF-8 严格性不足（替换符出现）→ 试 GB18030
                }
                return text;
            } catch (Exception ignored) {
                // 换下一编码
            }
        }
        throw new BizException("WL-IMPORT-400", "无法识别文件编码，请另存为 UTF-8 或 GBK 后重试");
    }

    /** 行解析 + 代码/名称双通道解析（watchlist_csv.py:76-202 对偶）。 */
    private List<Map<String, Object>> parseCsvCandidates(String text) {
        java.util.regex.Pattern codeRe = java.util.regex.Pattern.compile("(?<!\\d)(\\d{6})(?!\\d)");
        String[] lines = text.split("\r\n|\n|\r");
        boolean useTab = false;
        for (String line : lines) {
            if (!line.isBlank()) {
                useTab = line.chars().filter(c -> c == '\t').count()
                        > line.chars().filter(c -> c == ',').count();
                break;
            }
        }
        var all = instruments.all();
        Map<String, com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository.InstrumentRow> byCode =
                new LinkedHashMap<>();
        Map<String, com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository.InstrumentRow> byName =
                new LinkedHashMap<>();
        for (var row : all.values()) {
            if (row.code() != null && !row.code().isBlank()) {
                byCode.putIfAbsent(row.code(), row);
            }
            if (row.name() != null && !row.name().isBlank()) {
                byName.putIfAbsent(row.name(), row);
            }
        }
        java.util.LinkedHashMap<String, Map<String, Object>> bySymbol = new LinkedHashMap<>();
        java.util.LinkedHashMap<String, Map<String, Object>> unmatched = new LinkedHashMap<>();
        for (String line : lines) {
            if (line.isBlank()) {
                continue;
            }
            String[] cells = line.split(useTab ? "\t" : ",", -1);
            List<String> codes = new ArrayList<>();
            String nameCandidate = null;
            for (String cellRaw : cells) {
                String cell = cellRaw.trim();
                var matcher = codeRe.matcher(cell);
                boolean cellHasCode = false;
                while (matcher.find()) {
                    codes.add(matcher.group(1));
                    cellHasCode = true;
                }
                if (!cellHasCode && nameCandidate == null
                        && cell.chars().filter(c -> c >= 0x4E00 && c <= 0x9FFF).count() >= 2) {
                    nameCandidate = cell;
                }
            }
            var row = codes.stream().map(byCode::get).filter(java.util.Objects::nonNull)
                    .findFirst().orElse(null);
            if (row == null && nameCandidate != null) {
                row = byName.get(nameCandidate);
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("code", row != null ? row.code() : (codes.isEmpty() ? nameCandidate : codes.get(0)));
            item.put("symbol", row == null ? null : row.symbol());
            item.put("name", row == null ? null : row.name());
            item.put("matched", row != null);
            item.put("already_in_watchlist", false);   // 填充在下方统一回查
            if (row != null) {
                bySymbol.putIfAbsent(row.symbol(), item);
            } else if (item.get("code") != null) {
                unmatched.putIfAbsent(String.valueOf(item.get("code")), item);
            }
            // 无码无名行（表头）→ 丢弃
        }
        // already_in_watchlist 回查（import-codes 同口径）
        java.util.Set<String> existing = new java.util.LinkedHashSet<>();
        for (Map<String, Object> entry : watchlistExe.listEntries()) {
            existing.add(String.valueOf(entry.get("symbol")));
        }
        for (Map<String, Object> item : bySymbol.values()) {
            item.put("already_in_watchlist", existing.contains(item.get("symbol")));
        }
        List<Map<String, Object>> out = new ArrayList<>(bySymbol.values());
        out.addAll(unmatched.values());
        return out;
    }

    @PostMapping("/import-image")
    public Map<String, Object> importImage() {
        throw new BizException("WL-IMPORT-501",
                "截图识别需要 OCR provider，本部署未接入（见 /api/watchlist/ocr-status）");
    }

    // ------------------------------------------------------------ 自选 CRUD

    @GetMapping
    public Map<String, Object> list() {
        return symbols(watchlistExe.listEntries());
    }

    @PostMapping
    public Map<String, Object> add(@RequestBody AddCmd cmd) {
        return symbols(watchlistExe.add(cmd.symbol(), cmd.note(), cmd.group_id()));
    }

    @DeleteMapping
    public Map<String, Object> clear() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("removed", watchlistExe.clearAll());
        return body;
    }

    @PostMapping("/batch")
    public Map<String, Object> addBatch(@RequestBody BatchAddCmd cmd) {
        WatchlistExe.AddOutcome outcome = watchlistExe.addBatch(
                cmd.symbols(), cmd.note(), cmd.group_id(), cmd.group_ids());
        Map<String, Object> body = symbols(outcome.entries());
        body.put("added", outcome.added());
        return body;
    }

    /**
     * POST /api/watchlist/prepare 体 {symbols} → {results}：自选缺数显式补齐
     * （上游 daily_bootstrap.prepare 对偶；仅已保存自选，1–50 个，逐标的
     * ready/no_data/failed）。精确路径优先于 /{symbol} 变量路由。
     */
    @PostMapping("/prepare")
    public Map<String, Object> prepare(@RequestBody(required = false) Map<String, Object> body) {
        Object raw = body == null ? null : body.get("symbols");
        if (!(raw instanceof List<?> list)) {
            throw new BizException("WATCHLIST-PREP-002", "symbols 必须是数组");
        }
        List<String> symbols = list.stream().map(String::valueOf).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("results", prepareExe.prepare(symbols));
        return out;
    }

    @DeleteMapping("/{symbol}")
    public Map<String, Object> remove(@PathVariable String symbol) {
        return symbols(watchlistExe.remove(symbol));
    }

    @PostMapping("/{symbol}/top")
    public Map<String, Object> moveToTop(@PathVariable String symbol) {
        return symbols(watchlistExe.moveToTop(symbol));
    }

    @PutMapping("/{symbol}/group")
    public Map<String, Object> assignGroup(@PathVariable String symbol,
                                           @RequestBody GroupAssignCmd cmd) {
        return symbols(watchlistExe.setGroup(symbol, cmd.group_id()));
    }

    @PutMapping("/{symbol}/position")
    public Map<String, Object> setPosition(@PathVariable String symbol,
                                           @RequestBody PositionFlagCmd cmd) {
        return symbols(watchlistExe.setPosition(symbol, Boolean.TRUE.equals(cmd.position())));
    }

    // ------------------------------------------------------------ 分组族

    @GetMapping("/groups")
    public Map<String, Object> listGroups() {
        return groups(watchlistExe.listGroups());
    }

    @PostMapping("/groups")
    public Map<String, Object> createGroup(@RequestBody GroupNameCmd cmd) {
        WatchlistExe.CreateGroupOutcome outcome = watchlistExe.createGroup(cmd.name(), cmd.color());
        Map<String, Object> body = groups(outcome.groups());
        body.put("group", outcome.group());
        return body;
    }

    @PutMapping("/groups/reorder")
    public Map<String, Object> reorderGroups(@RequestBody GroupReorderCmd cmd) {
        return groups(watchlistExe.reorderGroups(cmd.ordered_ids()));
    }

    @PutMapping("/groups/{groupId}")
    public Map<String, Object> renameGroup(@PathVariable String groupId,
                                           @RequestBody GroupNameCmd cmd) {
        return groups(watchlistExe.renameGroup(groupId, cmd.name(), cmd.color()));
    }

    @DeleteMapping("/groups/{groupId}")
    public Map<String, Object> deleteGroup(@PathVariable String groupId) {
        WatchlistExe.DeleteGroupOutcome outcome = watchlistExe.deleteGroup(groupId);
        Map<String, Object> body = groups(outcome.groups());
        body.put("symbols", outcome.entries());
        return body;
    }

    @PostMapping("/groups/{groupId}/clear")
    public Map<String, Object> clearGroup(@PathVariable String groupId) {
        return symbols(watchlistExe.clearGroup(groupId));
    }

    @PostMapping("/groups/{groupId}/members/{symbol}")
    public Map<String, Object> addMember(@PathVariable String groupId,
                                         @PathVariable String symbol) {
        return symbols(watchlistExe.addToGroup(groupId, symbol));
    }

    /**
     * 跨分组批量移动/复制（上游 api/watchlist.py {@code POST /groups/{id}/transfer}）。
     *
     * <p>请求体 {@code {target_group_id, symbols, action}}（snake_case 契约键，与前端
     * vendor {@code api.watchlistGroupTransfer} 逐字对齐）；响应 {@code {symbols, changed}}。
     */
    @PostMapping("/groups/{groupId}/transfer")
    public Map<String, Object> transferMembers(@PathVariable String groupId,
                                               @RequestBody Map<String, Object> req) {
        String target = stringField(req, "target_group_id");
        String action = stringField(req, "action");
        List<String> symbols = new ArrayList<>();
        Object raw = req == null ? null : req.get("symbols");
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    symbols.add(String.valueOf(item));
                }
            }
        }
        WatchlistExe.TransferOutcome outcome =
                watchlistExe.transferMembers(groupId, target, symbols, action);
        Map<String, Object> body = symbols(outcome.entries());
        body.put("changed", outcome.changed());
        return body;
    }

    private static String stringField(Map<String, Object> req, String key) {
        Object value = req == null ? null : req.get(key);
        return value == null ? null : String.valueOf(value);
    }

    @DeleteMapping("/groups/{groupId}/members/{symbol}")
    public Map<String, Object> removeMember(@PathVariable String groupId,
                                            @PathVariable String symbol) {
        return symbols(watchlistExe.removeFromGroup(groupId, symbol));
    }

    // ------------------------------------------------------------ 报价/指标行

    @GetMapping("/quotes")
    public Map<String, Object> quotes() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("quotes", quoteQryExe.quotes());
        return body;
    }

    @GetMapping("/enriched")
    public Map<String, Object> enriched(@RequestParam(required = false) String ext_columns) {
        return enrichedQryExe.enriched(ext_columns);
    }

    // ------------------------------------------------------------ 辅助

    private static Map<String, Object> symbols(List<Map<String, Object>> entries) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("symbols", entries);
        return body;
    }

    private static Map<String, Object> groups(List<Map<String, Object>> groups) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("groups", groups);
        return body;
    }

    /** POST / 请求体（§2.4 AddRequest；note/group_id 可缺省）。 */
    public record AddCmd(String symbol, String note, String group_id) {
    }

    /** POST /batch 请求体（§2.4 BatchAddRequest；group_id/group_ids 可缺省）。 */
    public record BatchAddCmd(List<String> symbols, String note, String group_id,
                              List<String> group_ids) {
    }

    /** PUT /{symbol}/group 请求体（互斥设定；null = 移出全部分组）。 */
    public record GroupAssignCmd(String group_id) {
    }

    /** PUT /{symbol}/position 请求体（标记持仓布尔位；缺省按 false 处理）。 */
    public record PositionFlagCmd(Boolean position) {
    }

    /** 分组建/改请求体（§2.4 GroupNameRequest；color 缺省 = 保留现值——偏差记录：
     * TSP 空串重置缺省色，本侧一律保留现值，port-trace 同票登记）。 */
    public record GroupNameCmd(String name, String color) {
    }

    /** PUT /groups/reorder 请求体（数组顺序即定义顺序）。 */
    public record GroupReorderCmd(List<String> ordered_ids) {
    }
}
