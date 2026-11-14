# M4.5 挖掘面点亮偏差与验证记录（mining sidecar deviations）

里程碑：M4.5「挖掘面」（ADR-0007 受管 Python sidecar 首落地，票01-07）。
日期：2026-09-09。验证权威：CI run#63/#66/#67（Build & Test JDK25，ubuntu
runner，Testcontainers 全量）+ 本机真实数据面 API/E2E 留证（PG/Redis 55432/
56379 备用端口，`--app.data.dir` 指真实 TSP 目录 241 enriched 分区）。

## A. 端点映射与契约

- `MiningTspController` 全家族翻正（票04/05）：POST /runs（fail-closed 校验+
  签名去重 400+配额 429）、GET /runs（PG 分页）、GET /runs/{id}（双面投影）、
  GET /runs/{id}/events（SSE+Last-Event-ID+15s 心跳）、POST cancel（协作链）、
  GET result（409/422/200 三门）、POST /auto、GET /availability、GET /config、
  promote/publish。PATCH /config 与 DELETE /runs/{id} 初版 501——已分别于 G 节收口（PATCH 真实现 V23 mining_schedule 单行表；DELETE 占位移除：TSP 无此端点、vendored 前端不调用）。
- **Jackson3 序列化陷阱**：SB4.1 默认 Jackson3 把 Jackson2 JsonNode 序列化为
  空对象——控制器投影的 request/summary 一律经 `objectValue()` 转 Map（票04
  CI run#60 `factor_names=null` 根因）。
- **错误码拆分**：publish 达标门独立 `MINING-GATE`（CONFLICT→409）；
  `MINING-STATE` 保持 400（cancel 终态语义）——避免一码两 HTTP 期望。

## B. sidecar 传输与协议

- 每任务一进程直跑 `scripts/sidecar/mining_worker.py`；stdin 信封写完即关
  （worker 读至 EOF 才开跑）；stdout JSONL（progress 透传+末行 result）；
  取消走 `{run_id}.cancel` 信号文件（协作退出，取消路径优雅退出+15s watchdog
  ——票01 实证 `os._exit` 与 polars/duckdb 原生线程竞争 0xC0000005）。
- env 白名单 14 键（票01 13 键 + **LC_CTYPE**）：LC_CTYPE 是 JDK Linux
  ProcessBuilder 在 `env.clear()` 后仍注入的 locale 面（run#60 实证），
  非宿主泄漏，白名单明示。
- 信封 payload 恒定 `require_regime=false`（mining_runtime.py:938 缺省 True
  会尝试 regime 面——本仓无 regime 数据，直跑/编排必须同值，DualRun 测试
  run#58 教训）。
- **直跑对拍证据**（CI run#65，MiningSidecarDualRunConsistencyTest）：
  `[dual-run] 对拍一致：status=succeeded candidate_count=1
  artifact_keys=[candidates, correlation, factors, folds]`（Java 门房编排 vs
  直接 python，同 DATA_DIR 同参数——编排层零语义漂移）。

## C. 依赖与构建

- sidecar 最小依赖锁 `scripts/sidecar/requirements-mining.txt`（polars<1.45/
  numpy/pyarrow≥16/duckdb≥1.0/psutil/pydantic 链）；CI 由 setup-python +
  pip install 装备（028185ec1，修 run#56 的 ModuleNotFoundError: numpy）。
- **结果产物读取**：polars 写出的 parquet 无 avro schema——Java 侧读回用
  `duckdb_jdbc 1.5.5.1`（`read_parquet` 直读；Python 侧同生态）。parquet-avro
  仅覆盖本仓自产面；parquet-arrow 1.15 无 NIO 读取面；parquet-hadoop
  ParquetReader 撞 JDK25 UGI——三路排除后 duckdb 为最小解。
- COLA 6.x-SNAPSHOT vendor 入 `backend/local-mvn-repo` + file:// 仓库声明
  （df889ce09，修 CI 自 M0 起的解析失败）。

## D. 并发与状态机（CI 迭代教训）

- `MiningRunRegistry.complete`：PG 双写先于 `done=true` 发布（volatile 栅栏）
  ——轮询方（awaitDone/SSE 泵）见终态时 PG summary/artifact 已同步（run#60
  summaryJson=null 竞态教训）。
- `markRunning` 取消竞态防回退：cancel 先于异步 spawn 到达时不覆写
  cancelling→running（run#62 教训）。
- 全局 `Semaphore(1)` 槽泄漏防护：编排测试断言失败残留的 cancel 桩 run 会
  占死后续所有 run（run#58/62 教训）——测试 finally 兜底取消。
- 进程内配额计数跨测试共享：耗尽用例用独立 userId（run#58 USER_DUP_OTHER
  污染教训）。**生产实证**：本机 API 连续发起 5 run 后第 6 个 429
  （MINING-QUOTA）；user_config_values 提额即时生效（配置链无缓存）。

## E. 算法面移植与裁量

- **JLS 15.25 拆箱陷阱**（run#65）：`FactorBacktestExe.itemPayload` 的嵌套
  三元 `nw != null ? double : (tNaive != null ? double : null)` 外层推断为
  primitive double——null 分支遭拆箱，auto 全量批量首个样本不足因子即 NPE
  500。显式 if 修复（13b90fdc1）。M4 时代 batch 只跑选中因子未触发。
- strict 档折需求：工单「786」为 balanced 值笔误——TSP
  `NestedValidationConfig.strict()` 实为 756/126/126 → **1164**，
  availability 如实对齐 vendored 执行参数。
- strategy_ids 空清单放宽（TSP `default_factory=list` 契约——auto 链传空）。
- 签名指纹：V20 注释写 blake2b，JDK 无 BLAKE2——SHA-256 64 hex 同宽同域
  （票03 裁量，Java 侧去重不与 TSP 互校）；published_id `mined_<sha256[0:20]>`
  同口径。

## F. 票06 自定义因子导出

- **JSON id = 用户面 slug**（`uf_xxx`/`cf_xxx`）：运行期 id `u{userId}_` 前缀
  不匹配 store.py `^uf_[a-z0-9_]{1,40}$` pattern——工单「文件名=运行期 id」与
  store.py `save_one`（文件名=definition.id）冲突，以 store.py 语义为准；
  多用户防撞改「导出前清空目录、每 run 全量重建」。
- **factor_names 归一**：导出器同时把请求中「本用户已导出」的运行期 id 原位
  翻译为 slug——不翻译则 sidecar `known_ids` 门必拒（引用自定义因子的 run
  必然失败）。内置因子/draft/他用户 id 原样，交 worker 门 fail-closed。
- 引用链双路闭合（composite members + custom 公式词元）+ 状态无关导出；
  失败面 MINING-DATA/MINING-001 fail-closed（不发起半配置 run）。
- **上游限制承袭**：`load_into_registry` 对 custom 注册失败不延期重试（仅
  composite）——custom→custom 引用链在文件名字母序不利时 run 以 unknown
  factor 可见失败（TSP 同源；修复需改 vendored 原码，本票禁止）。
- **已知竞态（一期接受）**：导出在 submit 线程、全局信号量外，并发 submit
  可能交错清写共享目录（窗口极小；后续可移入临界区）。
- parquet 回链（promoted_candidate_id/published_strategy_id 写回
  candidates.parquet）未做——由 PG provenance 列（V22 部分唯一索引）承载
  幂等；如需回链须补 Java parquet 写面。

## G. 浏览器证据（票06②）

- **Workbench 翻正截图**（本机 3011 vite + BACKEND_PORT=8080，admin 会话）：
  `/factors?tab=mining` 「挖掘」tab 激活；配置面板三档「探索 · 219 日/均衡 ·
  786 日/严格 · 1164 日」；availability 真实接入横幅「当前范围 241 个交易日；
  探索档至少需要 219 个，可生成 1/1 个 outer folds」；因子目录 48/48；「最近
  运行」列全部历史 run（queued/cancelled/succeeded 状态徽标）。截图见会话
  artifacts（call_07f6be52…png）。
- **e2e-mining.mjs 12/12 × 2 轮 PASS**（run 发起→SSE→详情→result→promote
  幂等→publish 409→cancel 链→隔离）。
- **uf_ 因子端到端补证**：建目（POST /api/factors/custom）→ 激活（draft→active，
  /status 端点）→ run 引用 `u1_uf_mining_probe` → 导出器写
  `user_data/custom_factors/uf_mining_probe.json`（store 逐键）+ factor_names
  原位归一（PG request 无 u1_ 残留）→ sidecar 注册表加载并参与搜索（run
  succeeded，factor_count=1）。draft 不导（active 语义）+ worker known_ids 门
  fail-closed（draft 探针 run failed `unknown mining factors`）同轮实证。
- **「开始挖掘」点击之谜已解**（同日二次排查）：三处叠加——① 前端
  `runMining` 硬性前置 regime 核验（`/api/regime/latest` 本仓 404 → isError
  拦截）：后端补如实空形端点（`{"row": null}`，RegimeTspController）+ 移除
  vendored 前端的 regime 三段硬门（本仓 require_regime=false，环境分组合法
  为空——上游差异登记本节）；② 前端「实时行情开启」时点击走**二次确认块**
  （仍要开始/关闭实时并开始）——非无响应，是设计流程；③ 发起后结果视图崩
  `correlation.threshold.toFixed`——本仓投影漏 TSP 的 `correlation.threshold`
  键（request 阈值回填缺省 0.75），已补。修复后：前端原生点击→确认→发起→
  任务面板「挖掘中」→完成自动选中候选→结果视图完整渲染（48 因子全市场
  succeeded_with_budget_exhausted，58.3s/1.35GB 遥测）。
- **PATCH /config 真实现**（V23 mining_schedule 单行表 + PATCH 校验
  weekday 0..4/profile balanced|strict/至少一键）：周度调度器消费面仍未实现
  （V23 头注）——enabled=true 保存后不自动发起。
- **DELETE /runs/{runId} 占位移除**：TSP api/mining.py 无此端点、vendored
  前端不调用——M4 防御性占位对齐契约后移除。

## H. 验证面声明

- **CI 是 Testcontainers 测试的权威验证面**（本机无 Docker，ContainerFetch
  错为环境差异非代码问题）；run#63（票03/04）/run#66（票05+JLS 修复）全绿
  （217 测试）。本地全 reactor 不具备复跑条件，以 CI EXIT=0 等价留证。
- 本机 API/E2E 留证：真数据 run succeeded（1.5s/50 标的/241 bar，peak_rss
  296MB 遥测）；SSE 14 事件全链；promote 幂等双跑同 id；publish 409 reasons
  全文；跨用户 404；配额 429→提额即生效。
- 诊断临时文件（ci-job*.log 等）不入库；工单本地跟踪（.scratch gitignored）。
