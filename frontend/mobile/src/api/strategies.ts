import { apiGet } from './client'

// DSA 分析策略框架库（M12-P1 票）：strategies/*.yaml 15 套（daily_stock_analysis
// 原文移植）只读 REST 面。与 /api/strategies（交易策略目录，python 策略资产）
// 是两个域：这里是「怎么看」的分析框架（instructions 方法论全文 + market_regimes
// 行情适配标签），不产生标的清单（不荐股红线）。消费方：环境页「当前阶段适配
// 框架」区块（列表由 /regime/latest 的 suggested_strategies 附带，本面只取详情）。

/** 轻量行（列表/嵌入载荷；无 instructions 大文本） */
export interface AnalysisStrategyRef {
  name: string
  display_name: string
  description: string
  category: string
  aliases: string[]
  market_regimes: string[]
}

/** 详情（含 instructions 方法论全文 + 七条交易理念编号） */
export interface AnalysisStrategyDetail extends AnalysisStrategyRef {
  core_rules: number[]
  instructions: string
}

export const analysisStrategyApi = {
  list: (regime?: string) =>
    apiGet<{ strategies: AnalysisStrategyRef[]; total: number }>(
      `/analysis-strategies${regime ? `?regime=${encodeURIComponent(regime)}` : ''}`,
    ),
  detail: (name: string) =>
    apiGet<AnalysisStrategyDetail>(`/analysis-strategies/${encodeURIComponent(name)}`),
}
