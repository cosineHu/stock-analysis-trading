package com.cosine.stock.adapter.web.workbench;

import com.cosine.stock.app.fund.FundQryExe;
import com.cosine.stock.client.exception.FundErrors;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 基金查询端点（§10.11 基金 MVP，ADR-0009 workbench 查询面裸投影）：
 * <ul>
 *   <li>{@code GET /api/fund/profile?code=&type=}——基金资料（endpoints-fund.md §1）；</li>
 *   <li>{@code GET /api/fund/nav?code=&days=&type=}——净值历史（§3；days 1..1826
 *       就近映射上游固定枚举 range，越界 400）；</li>
 *   <li>{@code GET /api/fund/snapshot?code=&type=}——ETF/LOF 场内快照（§6）。</li>
 * </ul>
 * type 可选（otc/exchange/reits，缺省按代码后缀/首位推导，规则见
 * {@link FundQryExe#resolve}）。参数非法 fail-closed 400（FUND-001 缺省码，
 * ErrorHttpStatus 缺省分支）；上游侧失败/未就绪/不支持一律 200 + degraded=true
 * + note（M7/heatmap 模式，无 5xx）。响应键 {@code degraded/code/thscode/
 * fund_type/note/<profile|points|snapshot>}，行键 snake_case 在 exe record 经
 * @JsonProperty 映射。TTL 缓存在 exe 层（资料 15min/净值 300s/快照 60s）。
 */
@RestController
@RequestMapping("/api/fund")
public class FundController {

    private final FundQryExe fund;

    public FundController(FundQryExe fund) {
        this.fund = fund;
    }

    /** 基金资料面。 */
    @GetMapping("/profile")
    public Map<String, Object> profile(@RequestParam(required = false) String code,
                                       @RequestParam(required = false) String type) {
        FundQryExe.FundView<FundQryExe.ProfileView> view = fund.profile(code, type);
        return FundQryExe.toPayload(view, "profile", view.body());
    }

    /** 净值历史面（days 缺省 365；非法整数 400）。 */
    @GetMapping("/nav")
    public Map<String, Object> nav(@RequestParam(required = false) String code,
                                   @RequestParam(defaultValue = "365") String days,
                                   @RequestParam(required = false) String type) {
        int parsed = parseDays(days);
        FundQryExe.FundView<FundQryExe.NavView> view = fund.nav(code, parsed, type);
        return FundQryExe.toPayload(view, "points", view.body() == null ? null : view.body().points());
    }

    /** 持仓详情面（定期披露口径；3002 暂无披露如实 degraded note）。 */
    @GetMapping("/holdings")
    public Map<String, Object> holdings(@RequestParam(required = false) String code,
                                        @RequestParam(required = false) String type) {
        FundQryExe.FundView<FundQryExe.HoldingsView> view = fund.holdings(code, type);
        return FundQryExe.toPayload(view, "holdings", view.body());
    }

    /** 场内快照面（场外基金如实 degraded note——3004 无场内行情）。 */
    @GetMapping("/snapshot")
    public Map<String, Object> snapshot(@RequestParam(required = false) String code,
                                        @RequestParam(required = false) String type) {
        FundQryExe.FundView<FundQryExe.SnapshotRow> view = fund.snapshot(code, type);
        return FundQryExe.toPayload(view, "snapshot", view.body());
    }

    /** days 解析（fail-closed：非整数 400；护栏校验在 rangeOfDays）。 */
    private static int parseDays(String days) {
        try {
            return Integer.parseInt(days.trim());
        } catch (NumberFormatException e) {
            throw FundErrors.daysInvalid(days,
                    FundQryExe.MIN_DAYS, FundQryExe.MAX_DAYS);
        }
    }
}
