package com.cosine.stock.app.research;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.cosine.stock.app.regime.RegimeBuilderExe;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;

import org.springframework.stereotype.Service;

/**
 * 判断对账（M13-P2 票）：把快照冻结时刻<b>之后</b>发生的价格事实算出来，供
 * 前端与「当时的判断/环境」并置——VT review your calls 的事实半边。
 *
 * <p><b>红线（设计纪要 §四）</b>：本 Exe 只计算事实（区间涨跌/极值/回撤/
 * 量能对比），<b>不评对错、不打分、不生成复盘结论</b>——评价留给用户。
 * 价格面为前复权口径（enriched 15 列即前复权 OHLC，如实标注）。
 *
 * <p>锚定语义：{@code since} = 快照 as_of_date（判断发出日）；事实窗口 =
 * {@code (since, until]}（缺省最新分区日）。基准价取 {@code <= since} 最近
 * 一根收盘（停牌日天然顺延）；窗口空（快照当天/标的缺行）如实 {@code days=0}。
 */
@Service
public class RetrospectExe {

    /** 读取窗口护栏：锚点基准回看天数（停牌顺延寻基准用）。 */
    static final int ANCHOR_LOOKBACK_DAYS = 30;

    private final ParquetEnrichedRepository enriched;
    private final RegimeBuilderExe regimeBuilderExe;

    public RetrospectExe(ParquetEnrichedRepository enriched, RegimeBuilderExe regimeBuilderExe) {
        this.enriched = enriched;
        this.regimeBuilderExe = regimeBuilderExe;
    }

    /**
     * TSP thscode 形态归一：6 位数字 → 6 开头补 .SH，其余补 .SZ；已带后缀原样
     * （同 {@link com.cosine.stock.app.ai.research.ResearchTools} 口径——包私有
     * 不可跨包复用，本处复制并保持同步）。
     */
    static String normalizeSymbol(String symbol) {
        if (symbol == null) {
            return null;
        }
        String s = symbol.trim();
        if (s.matches("\\d{6}")) {
            return (s.startsWith("6") ? s + ".SH" : s + ".SZ");
        }
        return s;
    }

    /** 对账载荷：锚点基准 + 事后事实 + 当时/当前环境两行（细节见类注）。 */
    public Map<String, Object> retrospect(String symbol, LocalDate since, LocalDate until) {
        String code = normalizeSymbol(symbol);
        LocalDate end = until == null ? enriched.latestPartitionDate() : until;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("symbol", code);
        out.put("since", since.toString());
        out.put("until", end.toString());

        // 锚点基准：<= since 最近一根（快照 as_of 当日收盘；停牌顺延）
        List<EnrichedRow> anchorWindow = enriched.readDaily(code, since.minusDays(ANCHOR_LOOKBACK_DAYS), since);
        if (anchorWindow.isEmpty()) {
            out.put("facts", Map.of("days", 0,
                    "note", "锚定日附近无该标的行为（检查代码拼写，或标的未覆盖/停牌）"));
            out.put("disclaimer", "事实并置非对错评判；以上不构成投资建议");
            return out;
        }
        EnrichedRow anchor = anchorWindow.get(anchorWindow.size() - 1);
        Map<String, Object> anchorView = new LinkedHashMap<>();
        anchorView.put("date", anchor.date().toString());
        anchorView.put("close", anchor.close());
        out.put("anchor", anchorView);

        // 事实窗口 (since, end]
        List<EnrichedRow> window = enriched.readDaily(code, since, end).stream()
                .filter(r -> r.date().isAfter(since))
                .toList();
        out.put("facts", facts(anchor, window));
        out.put("regime_at_anchor", regimeAt(since));
        out.put("regime_latest", regimeAt(null));
        out.put("disclaimer", "事实并置非对错评判；以上不构成投资建议");
        return out;
    }

    /** 事实计算（前复权口径；窗口空 → days=0 如实）。 */
    private Map<String, Object> facts(EnrichedRow anchor, List<EnrichedRow> window) {
        Map<String, Object> f = new LinkedHashMap<>();
        if (window.isEmpty()) {
            f.put("days", 0);
            f.put("note", "锚定日之后尚无交易日（快照当日或数据未更新）——事实未发生，无从并置");
            return f;
        }
        double base = anchor.close();
        double last = window.get(window.size() - 1).close();
        double peak = base;
        double maxDrawdown = 0;
        double high = window.get(0).high();
        double low = window.get(0).low();
        for (EnrichedRow r : window) {
            if (r.high() > high) {
                high = r.high();
            }
            if (r.low() < low) {
                low = r.low();
            }
            if (r.close() > peak) {
                peak = r.close();
            }
            double dd = peak > 0 ? (r.close() / peak - 1) * 100 : 0;
            if (dd < maxDrawdown) {
                maxDrawdown = dd;
            }
        }
        f.put("days", window.size());
        f.put("first_date", window.get(0).date().toString());
        f.put("last_date", window.get(window.size() - 1).date().toString());
        f.put("last_close", round4(last));
        f.put("change_pct", round4((last - base) / base * 100));
        f.put("high", round4(high));
        f.put("low", round4(low));
        f.put("max_drawdown_pct", round4(maxDrawdown));
        Double volFirst = avgVolume(window, 0, 3);
        Double volLast = avgVolume(window, Math.max(0, window.size() - 3), 3);
        f.put("volume_first3_avg", volFirst == null ? null : Math.round(volFirst));
        f.put("volume_last3_avg", volLast == null ? null : Math.round(volLast));
        f.put("note", "前复权口径（enriched OHLC）；change_pct 以锚定日收盘为基准；"
                + "max_drawdown 为窗口内收盘峰谷最大回撤；量能均量为首/末 3 根均值（缺量如实 null）");
        return f;
    }

    /** 窗口切片均量（任一行为 null/全 null → null，不造 0）。 */
    private static Double avgVolume(List<EnrichedRow> window, int from, int n) {
        int to = Math.min(window.size(), from + n);
        double sum = 0;
        int cnt = 0;
        for (int i = from; i < to; i++) {
            Double v = window.get(i).volume();
            if (v != null) {
                sum += v;
                cnt++;
            }
        }
        return cnt == 0 ? null : sum / cnt;
    }

    /** regime 摘要一行（date null = 最新）；时序缺席如实 null（不造环境）。 */
    private Map<String, Object> regimeAt(LocalDate date) {
        Map<String, Object> raw = regimeBuilderExe.historyQuery(null, null, 1000);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) raw.get("rows");
        Map<String, Object> hit = null;
        for (Map<String, Object> r : rows) {
            LocalDate d = LocalDate.parse(String.valueOf(r.get("date")));
            if (date == null || !d.isAfter(date)) {
                hit = r;   // 升序扫尾 = <= date 最近一行（date null 即末行）
            } else {
                break;
            }
        }
        if (hit == null) {
            return null;
        }
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("date", hit.get("date"));
        v.put("phase", hit.get("phase"));
        v.put("state", hit.get("state"));
        v.put("score", hit.get("score"));
        return v;
    }

    private static double round4(double v) {
        return Math.round(v * 10000d) / 10000d;
    }
}
