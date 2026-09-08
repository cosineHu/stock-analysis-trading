package com.cosine.stock.domain.factor;

/**
 * 热度因子依赖列名（票 M4-08）：快照累积数据面经专用装载器按需物化的列
 * （非面板 bar 列——{@link FactorInputs#AVAILABLE_COLUMNS} 不含，目录覆盖档位
 * 据此推导降级标注；数据累积到位、装载器注入后面板可用，自动点亮）。
 */
public final class HeatColumns {

    /** 热股榜排名（fuyao hot-stock-list 快照累积，按 panel 行 (symbol,date) 对齐；缺值 NaN）。 */
    public static final String RANK = "heat_rank";

    private HeatColumns() {
    }
}
