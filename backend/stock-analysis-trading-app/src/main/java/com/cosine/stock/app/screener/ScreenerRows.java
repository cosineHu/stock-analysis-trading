package com.cosine.stock.app.screener;

import com.cosine.stock.domain.strategy.StrategyBar;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * screener 行透出（票 M2-07）：命中行 / market-snapshot / 连板梯队共用的
 * 「as-of 日 bar → JSON 行」整形。行 = symbol/date/name + {@link ScreenerFields}
 * 全列——ext_columns 请求的附加列天然在列（缺的元数据不臆造）；null 语义保留
 * （JSON null，不补零、不省略），与契约「NaN≡null」一致。
 */
public final class ScreenerRows {

    private ScreenerRows() {
    }

    /** 全列行（LinkedHashMap 保序：symbol/date/name 在前，bar 列按定义序；估值列由 RunExe 装饰）。 */
    public static Map<String, Object> row(String symbol, StrategyBar bar) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("symbol", symbol);
        row.put("date", bar.date().toString());
        row.put("name", null);
        for (String column : ScreenerFields.barColumns()) {
            double v = ScreenerFields.value(bar, column);
            row.put(column, Double.isNaN(v) ? null : v);
        }
        return row;
    }

    /** 附加列投影（ext_columns）：仅 bar 列可投影（估值列在 ladder/snapshot 视图
     * 无数据面，按未知列同语义忽略——不 500、不臆造）。 */
    public static void putExt(Map<String, Object> row, StrategyBar bar, String column) {
        if (!ScreenerFields.barColumns().contains(column) || row.containsKey(column)) {
            return;
        }
        double v = ScreenerFields.value(bar, column);
        row.put(column, Double.isNaN(v) ? null : v);
    }
}
