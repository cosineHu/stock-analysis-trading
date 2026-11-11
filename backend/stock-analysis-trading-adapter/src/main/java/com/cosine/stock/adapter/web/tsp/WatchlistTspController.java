package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.watchlist.WatchlistEnrichedQryExe;
import com.cosine.stock.app.watchlist.WatchlistExe;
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

    public WatchlistTspController(WatchlistExe watchlistExe,
                                  WatchlistQuoteQryExe quoteQryExe,
                                  WatchlistEnrichedQryExe enrichedQryExe) {
        this.watchlistExe = watchlistExe;
        this.quoteQryExe = quoteQryExe;
        this.enrichedQryExe = enrichedQryExe;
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
