// 管道同步 API（mobile-sync 票）：PipelineTspController 裸投影（TSP 风格，
// snake_case 契约键）。移动端此前无任何拉新数据入口——桌面「数据」页 /
// 看板「获取数据」独占 POST /api/pipeline/run；本模块补齐移动面。
import { apiGet, apiPost } from './client'

/** GET /api/pipeline/jobs 行（PipelineTspController#summary 投影） */
export interface PipelineJobSummary {
  id: number
  job_name: string
  trade_date: string | null
  status: string // 大写 RUNNING/SUCCEEDED/FAILED（展示层 toLowerCase）
  started_at: string | null
  finished_at: string | null
  duration_s: number | null
  error: string | null
}

export interface JobsResponse {
  active_id: string | null
  jobs: PipelineJobSummary[]
}

/** GET /api/pipeline/jobs/{id}（进度轮询面：任务级 progress，无分阶段日志） */
export interface PipelineJobDetail {
  id: string
  status: string // 小写 running/succeeded/failed
  stage: string
  progress: number
  stage_pct: number
  log: string[]
  started_at: string | null
  finished_at: string | null
  duration_s: number | null
  result: unknown
  error: string | null
}

/** POST /api/pipeline/run（{job_id, reused}；reused=true = 当日已有 RUNNING/SUCCEEDED 幂等复用） */
export interface RunResponse {
  job_id: string
  reused: boolean
}

export function jobs(): Promise<JobsResponse> {
  return apiGet<JobsResponse>('/api/pipeline/jobs?limit=20')
}

export function jobDetail(id: string): Promise<PipelineJobDetail> {
  return apiGet<PipelineJobDetail>(`/api/pipeline/jobs/${encodeURIComponent(id)}`)
}

/** 盘后管道异步启动；当日已 RUNNING/SUCCEEDED 时 reused=true 不重复执行 */
export function runPostMarket(): Promise<RunResponse> {
  return apiPost<RunResponse>('/api/pipeline/run')
}

// 聚合门面（trackApi 同款惯例）
export const pipelineApi = { jobs, jobDetail, runPostMarket }
