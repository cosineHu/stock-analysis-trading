# frontend · 前端工作台

双前端架构（详见 docs/INTEGRATION-PLAN.md §十一）：

| 子目录 | 内容 | 来源 | 里程碑 |
|---|---|---|---|
| `desktop/` | 桌面工作台（React18 + Vite + TS + Tailwind + ECharts） | **vendor** tick-stock-panel 前端（subtree，Tier B checkpoint） | M0 引入 upstream，M1 点亮 |
| `mobile/` | 移动工作台（mobile-first，PWA/App 多形态） | 自研 | M2 后启动，M9 收尾 |

> vendor 的 TSP 前端完整上游仓库位于 `external/tick-stock-panel/`（git subtree），
> `desktop/` 通过构建同步脚本引用其 `frontend/` 源码——保持 vendor 代码零改动
> 以保证上游 checkpoint 合并顺畅，本工程的扩展页经 TSP 前端 extensions 插槽挂载。

两个前端消费同一份后端契约（REST + SSE，`backend/stock-analysis-trading-adapter`），
认证共享（Redis session cookie，同域部署 `/` 与 `/m/`）。
