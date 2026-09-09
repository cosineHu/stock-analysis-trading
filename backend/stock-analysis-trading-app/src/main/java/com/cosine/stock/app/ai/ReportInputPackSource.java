package com.cosine.stock.app.ai;

import java.time.LocalDate;
import java.util.Map;

/**
 * 三时段日报的四专家数据段来源（票 M5-04 输入包接线缝）：调度编排链只依赖本接口——
 * 生产实现 {@link LiveInputPackSource} 接真实数据面（行情快照/enriched 末 5 日/fuyao
 * 池与竞价与热榜/M3 异动触发/M2 screener 当日运行）；单测传 stub 即可（票 02 编排
 * 同款可测缝）。
 *
 * <p><b>降级语义</b>（spec Q3）：任一数据面缺失不抛错、不跳过——实现侧经
 * {@code ExpertInputPack} 组装时以「（缺失）」占位如实标注，报告照常生成，
 * provenance.dataCoverage 由专家意见如实下降（票 04 调度面不改此语义）。
 */
public interface ReportInputPackSource {

    /** 焦点标的（code 为 thscode 规范形；name 可为 null——缺失由组装器占位）。 */
    record Focus(String code, String name) {
        public static Focus of(String code, String name) {
            return new Focus(code, name);
        }
    }

    /** 焦点标的（调度面 = 轮询池首选标的；无池 → code null，全段按缺失降级）。 */
    Focus focus();

    /**
     * 组装四专家数据段（键 = {@code AnalysisOrchestrateExe.EXPERT_*}）：
     * periodLabel 取中文三档（盘前/午盘/盘后，与编排产物时段同值）。
     */
    Map<String, String> segments(String periodLabel, LocalDate tradeDate, Focus focus);
}
