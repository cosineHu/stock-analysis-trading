package com.cosine.stock.app.factor;

import com.cosine.stock.app.screener.ScreenerFields;
import com.cosine.stock.domain.factor.FactorInputs;
import com.cosine.stock.domain.factor.FactorMatrix;
import com.cosine.stock.domain.strategy.StrategyBar;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 因子面板构建（票 M4-05）：策略窗口（symbol → bar 升序序列）→
 * {@link FactorMatrix}——与 ScreenerMarketView/ScreenerFields 同源取数
 * （{@link ScreenerFields#value} 单一字段表，无第二套特征计算）。
 *
 * <p>列集 = {@link FactorInputs#AVAILABLE_COLUMNS}（47 列）：turnover_rate
 * <b>不入面板</b>（数据面未接线，值恒 null——构建全 NaN 列会冒充「列存在」，
 * 破坏 E013 fail-closed 语义与目录降级标注的一致性）。行序：symbol 升序、
 * symbol 内 date 升序（{@link FactorMatrix#of} fail-fast 校验）。
 */
public final class FactorPanelBuilder {

    private FactorPanelBuilder() {
    }

    /** 构建面板（空窗口 → 0 行面板；bar 序列须已按 date 升序）。 */
    public static FactorMatrix build(Map<String, List<StrategyBar>> windows) {
        List<String> symbols = new ArrayList<>();
        List<LocalDate> dates = new ArrayList<>();
        Map<String, double[]> columns = new LinkedHashMap<>();
        for (String column : FactorInputs.AVAILABLE_COLUMNS) {
            columns.put(column, new double[0]);
        }
        int rows = 0;
        for (Map.Entry<String, List<StrategyBar>> e : windows.entrySet()) {
            List<StrategyBar> bars = e.getValue();
            if (bars.isEmpty()) {
                continue;
            }
            rows += bars.size();
            for (int i = 0; i < bars.size(); i++) {
                symbols.add(e.getKey());
                dates.add(bars.get(i).date());
            }
        }
        if (rows == 0) {
            return FactorMatrix.of(symbols, dates, columns);
        }
        for (Map.Entry<String, double[]> entry : columns.entrySet()) {
            entry.setValue(new double[rows]);
        }
        int cursor = 0;
        for (Map.Entry<String, List<StrategyBar>> e : windows.entrySet()) {
            for (StrategyBar bar : e.getValue()) {
                for (String column : FactorInputs.AVAILABLE_COLUMNS) {
                    columns.get(column)[cursor] = ScreenerFields.value(bar, column);
                }
                cursor++;
            }
        }
        return FactorMatrix.of(symbols, dates, columns);
    }
}
