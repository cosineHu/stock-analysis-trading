# M3 点亮偏差记录（票09：Monitor/提醒链收口）

- **日期**: 2026-09-08
- **关联**: 票 09（M3 验收：盘中触发→SSE 弹窗+带原因外推送——收口）、docs/api-contract.md §2.7/§2.1/§2.5、`docs/m2-lightup-deviations.md`（范本与 M2 先例）、`.scratch/m3-monitor-notify/issues/01..08`（各票「实现偏差/遗留」为本文档主要来源）
- **范围**: M3 八票（01 watchlist、02 fuyao 官方梯队、03 monitor-rules CRUD、04 alerts 存储+SSE/外推+dev 端点、05 评估引擎、06 四类规则接入、07 异动解释层+abnormal 双端点、08 lots）移植面的全量契约偏差汇总与收口状态（**后端对齐** = 按契约实现；**[shim]** = 形状收口但语义有意收窄；**[勘误]** = 记录在案待后续里程碑；**[前端降级]** = 前端容错/交互退化声明）。port-trace（`docs/upstream/port-trace.yaml`）M3 全部条目已逐一核对：票01（WatchlistExe/QuoteQryExe/EnrichedQryExe）、票02（FuyaoClient 四族）、票03（MonitorRuleExe/MonitorOptionsExe）、票04（AlertRepository/AlertEventPublisher/AlertExe/LadderDevExe）、票05（MonitorEngineExe/MonitorEvaluate）、票06（VolumeDeltaWindows/AbnormalMoves）、票07（FuyaoClient anomaly/AnomalyReason/AnomalyReasonExe/AbnormalViewExe）、票08（LotTspController/LotExe/Lots/LotRepository）——与基线 commit（tick-stock-panel e9359c4fa77e / financial-api 765513c26160）一致，条目齐全无缺登记。
- **验证**: `backend/start/src/test/`（MonitorApiFlowTest、AlertApiFlowTest、MonitorEngineFlowTest、AbnormalApiFlowTest、LotApiFlowTest、WatchlistApiFlowTest、ScreenerApiFlowTest[M3 位]、RealtimeSseFlowTest 等）+ `scripts/dev/e2e-monitor.mjs`（14 步全 PASS，独立复跑第二遍 14/14 交叉确认，见 `.scratch/m3-monitor-notify/issues/09-e2e-monitor-evidence.log`，真实 TSP 数据 as_of=2026-09-04）。

## A. monitor-rules 模型面（票03，§2.7 = 后端对齐）

| # | 端点/面 | 偏差 | 收口 | 后续 |
|---|---|---|---|---|
| A1 | `DELETE /api/monitor-rules/{id}` | 未知/他人 id → **400 MONITOR-010 代 TSP 404**（工单契约定式，COLA BizException 统一映射；alerts 侧按 ts 删则定 404，两域刻意区分） | 后端对齐（工单明示） | — |
| A2 | `POST /api/monitor-rules` scope=sector | TSP 拒收 sector 保存；本侧**可存 + runtime_warning**（工单/spec 明示；板块数据面未接入，见 C 节 C1） | [shim] 可存降级 | sector 数据面随板块行情票排期 |
| A3 | `POST /api/monitor-rules` | POST = upsert（保留 created_at，TSP save_rule 同语义）；规则 id 保持 TSP `ID_RE ^[a-z0-9_]{1,40}$`、缺省服务端 uuid hex 兜底；未知键不静默丢弃（Map 透传 jsonb 完整保真） | 后端对齐 | — |
| A4 | `POST /api/monitor-rules/seed` | **幂等**（固定 demo_monitor_* id，8 type × symbols/all/sector 覆盖，本侧 9 条）；TSP 每次 `demo_{ts}` 新建非幂等。工单授权自行定义 | [勘误] | — |
| A5 | 阈值字段白名单 | `threshold_fields` = 本仓 M2 指标真实面（≈ ScreenerFields.barColumns，40 列），窄于 TSP 全量 ALLOWED_FIELDS；未接线列保存 400 fail-closed——options 能选出的字段 POST 必然接受（同源不变量） | [勘误] | 列随指标落盘扩面 |
| A6 | 上限判定 | per-user 规则上限（app.monitor.max-rules-per-user=50，仅新建计数）check-then-act 非原子（单用户自并发低危，票03 审查记录） | [勘误] | 引擎票/事务票收拢 |
| A7 | 托管保护 | lot_id 命名空间 409（MONITOR-014）票03 未做、票08 显式承接（见 E 节 E3） | 后端对齐（票08） | — |
| A8 | safe/esc 净化助手 | WatchlistErrors/MonitorErrors/MonitorRules 三份拷贝（票03 遗留 nit，观感面） | [勘误] | 风格收口票上提共享 |
| A9 | `GET /api/monitor-rules/options` | 11 键形状完整（vendored api.ts L961-978）：builtin_signals/custom_signals **已接线（2026-11-14，checkpoint §二十六）**——§二十一/二十二物化后空集口径过时：builtin = registry 可求值策略（key=`signal_<id>`）、custom = 当前用户信号库 enabled!=false（key=`csg_<id>`，禁用/草稿不出选项）；key 即 truth 求值字段名（options 能选出 → 保存必可达）。上游 builtin=分时信号列 INTRADAY_SIGNAL_LABELS——本仓无分时面，registry 信号列是同位置的 builtin 求值面（架构适配）；sector_targets 三类空集（THS 板块面未接入）；intraday_signal_support = 不可用声明（available=false/source=null/max_symbols=0/reason 固定文案）；**types 8 项不含 ladder**（TSP 同表——封单规则由天梯页托管，本仓经 dev 端点/引擎可达） | [勘误] 已收口（信号族）/ [shim] 保留（sector/分时族） | 板块面/分时面随对应数据票 |

## B. alerts 存储 + SSE/外推发布链（票04）

| # | 端点/面 | 偏差 | 收口 | 后续 |
|---|---|---|---|---|
| B1 | 存储语义 | TSP jsonl 追加 + 滚动清理（7 天/5000 条）→ PG V14 单表 + **写时惰性保留清理**（保留窗 30 天 × 5000 条交集，插入后顺手删，不建定时任务——工单明示二选一） | [勘误] 宽化默认 | 需要时补定时清理 |
| B2 | `POST /api/monitor-rules/test-ladder`、`/trigger-ladder` | **体: 完整 MonitorRule**（对请求体单条规则演练求值/真实触发）≠ TSP 无体遍历存量规则（改良：契约元素自带 symbol；api-contract 票04 已回写正文）。非 ladder 类型 400 MONITOR-008、scope=sector/watchlist_group 无求值面 400 MONITOR-012、无命中 trigger 400 MONITOR-012（TSP HTTPException(400) 同语义）；not_triggered 上限 500、单请求命中上限 50（防响应放大/线程占用） | 后端对齐（api-contract 已回写） | — |
| B3 | 封单数据面 | TSP depth5 五档封单 → 本仓**票02 fuyao 官方涨停池**（depth 面未接入，spec Out of Scope）：sealed_amount=seal_money 直比、sealed_vol=seal_money/(last_price×100) 官方量价推导；告警 source 恒 `ladder`（TSP `depth` 源标记面不存在） | [勘误] depth5 未接入 | depth 数据面随 TickFlow depth 票 |
| B3a | limit-ladder 行语义 | `is_one_word` 无本地 bar → **null**（TSP 恒 false——本侧不以 false 冒充「非一字」，TS falsy 等价）；`counts_raw` 恒为**本地连板计数基线**（与 TSP「raw≥corrected」关系有意反转，两口径可对账——票02 已声明） | [勘误] 口径分面 | — |
| B4 | down 侧翘板预警 | direction=down 恒 not_triggered（跌停池端点不在票02 四族，无跌停封单源；涨停池封单不得产出「翘板预警」语义错位——reason 文案如实声明） | [勘误]（票02 同条目） | limit-down-pool 接入票 |
| B5 | SSE strategy_alert | §2.1 data={alerts:[StrategyAlertEvent[]]} AlertEvent 契约键全集 canonical 化、缺源 null 保留；**按用户定向**（多用户隔离红线——TSP 全局扇出为单人自托管语义不沿用）；同批 trigger 事件 ts 逐条 +1ms 保「按 ts 删单条」身份语义；storeAndBroadcast（落库+SSE 不外推）= TSP seed 同语义 | 后端对齐（改良已声明） | — |
| B6 | 外推 | MONITOR_HIT 复用 M1 NotifyDispatchExe（无路由/停用 = 仅落库+SSE 不报错；throttle 聚合/免打扰/渠道失败隔离全复用）；title=rule_name、message=事件 message 组装稳定。**E2E 离线演练不覆盖外推真实渠道**（无外部渠道可投递），webhook 面由 AlertApiFlowTest Order5+（WireMock 断言）覆盖 | [勘误] 演练口径 | — |
| B7 | `GET /api/alerts` | days 缺省 7 / limit 缺省 5000、越界护栏收敛不报错；**total = 未过滤总数**（days 过滤行不进列表但计入 total，TSP 同语义）；ext_columns 静默忽略（无扩展数据面，api-contract 已记）；DELETE /{ts} 未命中 **404 ALERT-001**（与 A1 的 400 刻意区分——TSP 同 404 语义） | 后端对齐 | — |
| B8 | `POST /api/alerts/seed` | 16 模板全量镜像；每次调用真实追加**非幂等**（TSP 同语义）；strategy 型 type 按消息推导 new_entry/dropped | 后端对齐 | — |
| B9 | store() 原子性 | 逐行 autocommit 非批原子（javadoc 如实声明；单条告警为主路径） | [勘误] | 批量事务票 |

## C. 评估引擎与规则类型（票05/06）

| # | 面 | 偏差 | 收口 | 后续 |
|---|---|---|---|---|
| C1 | sector 类规则 | **runtime_warning 降级**：板块行情/THS 板块数据面未接入——sector scope 规则可存但求值面恒不触发（truth 条件恒 false 同族），保存/读取面 runtime_warning 静态文案稳定可断言 | [shim] | 板块数据面票 |
| C2 | volume_delta basic_filter | market_cap/float_cap 族无股本源（SnapshotQuery 无 total_shares/float_shares）→ 该过滤项整体跳过并 debug 留痕（不按缺源滤出——否则默认 basic_filter 含 market_cap_min 的规则永不触发，与票意相悖）；exclude_st 走快照 name | [勘误] 缺源跳过 | 股本源随 instruments 票 |
| C2a | volume_delta 口径 | TSP 为「相邻两次全市场快照差值」单轮口径 → 本仓按工单契约为**窗口差分序列口径**（window_minutes 1/3/5/10/15，状态机分支逐条镜像；S4 向量按原语义移植、阈值/批量/过滤按行级语义移植） | [勘误] 票06 已声明 | — |
| C3 | abnormal 数据口径 | **裸动量近似**：deviate_Nd 应为个股−基准指数动量，指数日频面未接线 → 以裸 N 日累计涨跌幅近似（阈值表含义不变，近似口径如实声明） | [勘误] | 指数数据面票 |
| C4 | depth5 封单告警 | 引擎 ladder 评估与 dev 端点同数据面 = 官方池（B3），TSP depth5 路径未移植 | [勘误]（B3 同条目） | depth 票 |
| C5 | 竞价轮 | 竞价落定专项轮（09:15–09:30 final 优先 live 兜底）scope 限 symbols/all（上游竞价批量按显式代码集设计，watchlist_group scope 无竞价求值面）；窗外语义 = 不跑竞价轮（status.auction_skip_reason 留痕：3002/无密钥/窗外）；竞价轮与主轮共享 cooldown | [勘误] | group scope 竞价面随需求票 |
| C6 | 市场产物新鲜度 | market 类规则读 M2 市场指标产物 readLatest——**无新鲜度下界**：管道停摆多日时以陈旧产物持续告警（cooldown 限频不限龄，票06 遗留） | [勘误] | 产物时效票 |
| C7 | strategy direction 缺省 | 只订 pool_exit 未显式 direction 的规则静默无入场事件（TSP 缺省 entry 语义镜像；票05 遗留——可在保存面 runtime_warning 收口） | [勘误] | 保存面告警票 |
| C8 | 富化/取数延迟上界 | 引擎锁内 ladder 官方池/竞价取数（TTL 缓存挡重复，无正确性危害）；abnormal/监控富化同步复用重试矩阵（专用短超时/异步预取未做——票07 遗留收口评估） | [勘误] | 引擎性能票 |
| C9 | cooldown/状态 | cooldown 键 **userId\|ruleId\|symbol\|eventType**（票08 审查收口：跨用户 lot_ 命名空间碰撞可压制他人告警；进程内 Map，重启清空=冷却重置，声明）；跨日重放交给 cooldown；每用户每轮事件上限 20 截断 WARN（TSP >5 只合并批量事件不移植） | 后端对齐（已声明） | — |
| C10 | 缺列语义 | TSP 缺失列「整规则裁空」→ 本侧逐条件判 false（工单明示；truth op 恒 false 同族）——NaN≡null fail-closed 不补零 | 后端对齐（工单契约） | — |

## D. 异动解释层 + abnormal 双端点（票07）

| # | 端点/面 | 偏差 | 收口 | 后续 |
|---|---|---|---|---|
| D1 | `bench_rt_pct` | **恒 0.0**（指数实时面未接线；TSP 缺数据同值 0，不臆造） | [勘误] | 指数实时票 |
| D2 | `name` | instruments 名称表未建 → name 快照缺失 null（M2 C1 同源，前端渲染「—」） | [勘误] 前端降级 | instruments 票 |
| D3 | intraday 信号口径 | **日频终态**：enriched 无 signal_* 落盘列，信号由日频行+板块涨跌幅限制逐行推导（broken/recovery/new_high/new_low/volume_surge/limit_up/limit_down 七类词表/优先级/counts chips 全镜像）；TSP 为盘中刷新 enriched——30 分钟窗/速度六类依赖引擎轮询序列态，不在无状态端点复现 | [勘误] | 盘中信号落盘票 |
| D4 | coverage/leader 键 | 属 AlertEvent ext 键，不在 AbnormalOverview/IntradayPayload 形状（前端不消费） | 后端对齐 | — |
| D5 | 异动原因注入 | AlertReasonExe 尽力而为：无 SYSTEM 密钥/3002/网络/限流耗尽一律降级为无原因不阻断；message 附加「原因: {官方解读}」+ ext 键 anomaly_reason/anomaly_labels/anomaly_keywords（本仓键名定义——abnormal_* 已被票06 自检标签占用）；seed 演示数据不富化；短 TTL 正/负缓存（负缓存 = 失败同 TTL 至多一次上游调用）。§3 anomaly-analysis-list（全市场扫描）不消费（无消费面，按标的族已覆盖） | 后端对齐（注入面为本仓增强，TSP 无该面） | — |
| D6 | 端点参数 | min_closeness/limit ge/le 越界 → 400 MONITOR-013（TSP FastAPI 422 本仓统一 400）；overview 全市场视图登录即可读（非 per-user） | 后端对齐 | — |
| D7 | MONITOR-013 safe() | 错误消息洗掉参数名可读性（票07 遗留 nit，观感面） | [勘误] | 风格收口票 |

## E. watchlist（票01）与 lots（票08）

| # | 面 | 偏差 | 收口 | 后续 |
|---|---|---|---|---|
| E1 | watchlist 并发/色值 | 同用户并发写无事务包裹（UNIQUE 撞击落 500 而非幂等 200、insertGroup MAX(sort)+1 读算写可重复——单用户自并发低危，全仓无 @Transactional 先例）；color 空串语义：TSP 空串重置缺省色，本侧一律保留现值（port-trace 已记）；symbol 归一为自仓增强（TSP 无校验） | [勘误] | 事务票 |
| E2 | watchlist [M6+] 面 | ocr-status/import-image/import-csv/import-codes 未做（§2.4 标 [M6+]）；quotes 面读全局快照缓存（不新拉上游、只出缓存命中——不随用户放大） | 后端对齐/范围裁剪 | [M6+] |
| E3 | lots 未知 id/托管保护 | DELETE/upsert 未知 id **400 LOT-001**（TSP 文件存储无此分支，工单契约定式）；托管保护 409 MONITOR-014（lot_{存活批次id}_p/_d 命名空间，TSP rule.lot_id 409 服务端化映射；409 先于 400 validate 的窄交集回包码差异已声明） | 后端对齐（工单契约） | — |
| E4 | lots 派生规则 | **虚拟规则架构**：TSP 把派生规则写进 monitor_rules 存储并重载引擎；本仓引擎每轮从 lots 表现读（不落表、增删改下一轮即反映、删除即撤销）；到期面 = remind_date+lead_days → date 虚拟规则（无 remind_date 不产到期面），触发由引擎轮询驱动（离线参数下停用——E2E 口径见 G 节） | 后端对齐（架构差异有据已声明） | — |
| E5 | lot 事件预算 | 与监控规则共享每用户每轮事件上限，无独立子额度（票08 遗留 nit） | [勘误] | 需要时留独立预算 |
| E6 | lots 校验 | qty>0（TSP ≥0 允许 0 股批次）、数值上限护栏（pct≤10000/lead_days≤365/qty≤1e12/cost≤1e9，TSP 无上限）、symbol canonical 归一 | 后端对齐（工单契约） | — |

## F. 打包/启动踩坑（非契约偏差，随本票发现记录）

- `-pl start spring-boot:run` 前必须先 `-pl start -am install -DskipTests` 刷新 `~/.m2` SNAPSHOT 构件（M2 F 节同条目，本票复现核实）；`spring-boot:run` 不能与 `-am` 同用。
- **本机环境事实（mirrored WSL2，端口占位真凶=iphlpsvc）**：Windows 侧 svchost（实为 **iphlpsvc/IP Helper 服务**）对 5432/6379 幽灵监听（LISTEN 但连接全拒），docker `run -p 5432:5432` 报 address already in use；该占用**跨 winnat 重启、跨 HNS 重启、跨 `wsl --shutdown` 持续**（逐一实测排除），且镜像栈被快速重启搅乱后还会连带幻影占用 55432/2375 等其它端口（波动性）。已实施：**iphlpsvc 置为手动启动（demand）**——重启电脑后幻影不再回归，`scripts/dev/migrate-standard-ports.sh` 一键把容器迁回标准端口（命名卷数据无损，`MSYS_NO_PATHCONV=1` 必须——Git Bash 路径转换会毁掉 `-v`/`-e` 的 Linux 路径，本票实测踩坑）。**重启前过渡态**：容器在 55432→5432、56379→6379（启动注入 `--spring.datasource.url=jdbc:postgresql://127.0.0.1:55432/stock?stringtype=unspecified --spring.data.redis.port=56379`）。容器：pgvector/pgvector:pg18-trixie（volume pgvector_data，stock/stock_e2e 库）+ redis:7.2-alpine（volume redis_data），Flyway 自动迁移 V1–V15。
- 其余同 M2 F 节：本地 PG+redis 常驻即可起后端；真实 TSP 数据目录 `--app.data.dir=D:/MyCode/PycharmProjects/tick-stock-panel/data` 只读挂载（enriched 241 分区/5548 标的，E2E 留证 as_of=2026-09-04）。

## G. E2E 演练口径

> **点亮页面映射**：Watchlist 页+Screener 星标（票01，步骤 3）· Monitor 页规则管理+告警流（票03/04，步骤 4-10）· LimitUpLadder 页 M3 列（票02，步骤 11）· AbnormalMoves 页（票06/07，步骤 12）· Lots 页（票08，步骤 13）；vendored 前端零修改，页面消费即端点契约。

- 脚本：`scripts/dev/e2e-monitor.mjs`（API 契约级，范本 e2e-screener.mjs：BACKEND_BASE/FRONTEND_BASE/E2E_PASSWORD 环境变量、[PASS]/[FAIL] 逐行）。14 步：① 前端 vite 可达 → ② 登录链（status→setup/login→me=admin）→ ③ watchlist 加标的+分组（票01）→ ④ monitor-rules CRUD（price 规则 upsert/DELETE 400 MONITOR-010，票03）→ ⑤ options 11 键形状 → ⑥ seed 幂等 → ⑦ test-ladder 演练 200 + **零落库断言**（alerts total 前后不变）+ not_triggered reason 文案键（票04）→ ⑧ trigger-ladder 离线口径 400 MONITOR-012（见下）→ ⑨ **SSE strategy_alert 事件捕获**（GET /api/intraday/stream 流式订阅 + POST /api/alerts/seed 驱动 storeAndBroadcast 发布口；断言 event 名、data={alerts:[…]}、AlertEvent 契约键全集、落库同步 +2）→ ⑩ alerts 历史过滤（days/limit/source/type + total 非过滤计数）+ 单删 200/重复删 404 ALERT-001/清空 {ok,cleared} → ⑪ limit-ladder sealed 列 + source 键 {up:local,down:local} + sealed_ready=false（票02）→ ⑫ abnormal 双端点形状（票07）→ ⑬ lots CRUD + 派生命名空间联动（虚拟派生规则不落 monitor-rules 表断言，票08）→ ⑭ 未登录 monitor/alerts/abnormal/lots/watchlist 全 401。
- 离线参数：`--app.pipeline.enabled=false --app.poll.trading-hours-gate=false --app.poll.trading-day-probe=false`（引擎停用；vite 代理 `BACKEND_PORT=8080 npx vite --port 5173`；生产不得关闭交易时段门控，M1/M2 G 节同口径）。
- **trigger-ladder 离线口径（核实声明）**：无 FUYAO_API_KEY 时官方涨停池缺失 → 本地连板回退（无封单口径）→ 恒全 not_triggered → trigger-ladder 恒 400 MONITOR-012（端点路由/校验/发布口装配经此留证）。**真实触发链（命中 → 落库 → SSE → 外推 → 富化同带原因）由 AlertApiFlowTest / MonitorEngineFlowTest（WireMock 全栈回放，Order12-13 断言三面同带 anomaly reason）覆盖**；E2E 的 SSE 面以 alerts/seed 驱动同一发布口（storeAndBroadcast = 落库+定向 SSE，TSP seed 同语义）捕获 strategy_alert 事件（seed 不富化，无 reason 键——富化键形状由上述 S1 断言）。lots 到期触发同理由引擎驱动，离线以派生命名空间联动留证（步骤 13）。
- **浏览器人工点验未执行声明**：本票点亮留证为 **API 契约级**（M2 同口径）——SSE 弹窗的前端 toast/铃铛渲染、Monitor 页交互动线未做浏览器人工点验；前端消费形状以 vendored api.ts 逐键对齐（各票 S1 FlowTest）与 E2E 断言为据。
- 留证：`.scratch/m3-monitor-notify/issues/09-e2e-monitor-evidence.log`（14/14 PASS ×2 遍独立复跑交叉确认；日志不含密钥明文）。

## H. 验收声明与勘误回写核对（票09 本票收口）

- **INTEGRATION-PLAN §六 M3 行验收「盘中触发→SSE 弹窗+带原因外推送」达成**：引擎/trigger-ladder 命中 → AlertEventPublisher 单一发布口 → ① 落库（V14）→ ② SSE `strategy_alert` 定向推送（E2E 步骤 9 实捕获 + MonitorEngineFlowTest 断言）→ ③ MONITOR_HIT 外推（四渠道复用 M1 NotifyDispatchExe）→ ④ fuyao 异动原因富化（message「原因: …」+ ext anomaly_* 键，三面同带——MonitorEngineFlowTest Order12-13）。验收达成（SSE 弹窗的前端 toast 渲染面以 vendored api.ts 形状对齐 + G 节人工点验未执行声明为据；各降级面已按 A–E 节登记归属，无其他保留项）。
- **api-contract.md 回写核对**：票02 已回写 limit-ladder `source/counts_raw/sealed_*` 键（§2.5 [M3] 位正文在）；票04 已回写 test/trigger-ladder 请求体与响应形状、alerts total/ext_columns 语义（§2.7 正文在）；票07 abnormal 双端点 Query 形状在；票08 lots 三端点在。本票核对无新增形状漂移，**无需进一步勘误回写**。
