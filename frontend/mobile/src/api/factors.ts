// 因子库 API（mobile-factors 票）：FactorTspController GET /api/factors 只读镜像
// （桌面 custom/source-packages 与因子面板的目录面）。移动面只做**浏览与检索**：
// 目录（79 项内置 + 本用户自定义/复合）、按分组/可用性筛选、搜索 id/label、
// 展开看公式/预热/依赖/口径；新建与试算（validate/trial/custom）留桌面——
// 公式编辑是重表单且需即时编译反馈，移动端不适合。
// 口径要点：
//  - available=false + missing_dependencies 如实展示（缺列因子算不出来，不隐藏
//    也不假装可用——零编造）；
//  - warmup_bars 是沿依赖链累计的预热根数（ma20_bias 报 1 是声明值，服务端已
//    修正为累计值）；
//  - status/archived 仅本用户自定义/复合因子有值，内置为 null（如实显示）。
import { apiGet } from './client'

export interface FactorItem {
  id: string
  label: string
  group: string
  /** base = 原子因子；virtual = 派生/复合 */
  kind: string
  version: number
  formula: string
  direction: string
  unit: string
  /** 沿依赖链累计的预热根数 */
  warmup_bars: number
  pit: boolean
  asset_types: string[]
  stability: string
  scale_free: boolean
  dependencies: string[]
  available: boolean
  /** 不可用时缺失的输入列（如 turnover_rate / pb_latest） */
  missing_dependencies: string[]
  lang: string
  /** 本用户自定义/复合因子的生命周期状态；内置为 null */
  status: string | null
  archived: boolean
}

export type FactorAssetType = 'stock' | 'etf'

export const factorApi = {
  /** GET /api/factors?asset_type=stock|etf（缺省=全部适用） */
  list: (assetType?: FactorAssetType) =>
    apiGet<{ factors: FactorItem[] }>(
      `/factors${assetType ? `?asset_type=${assetType}` : ''}`,
    ),
}
