package com.cosine.stock.client.exception;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 错误码 → HTTP 状态注册表（票 M6-01，架构评审候选 2）：client 侧单点知识，
 * {@code GlobalExceptionHandler} 查表分发——新域错误码在此登记后 adapter 不再
 * 感知具体码表（此前每个新域都要在 handler 的四个 Set.of 之一加码）。
 *
 * <p><b>为何集中登记表而非各 Errors 类 static 块自注册</b>：String 常量按
 * JLS §4.12.4 属 constant variable，引用处在编译期内联、<b>不触发</b>所在类
 * 初始化（JLS §12.4.1）——而生产路径恰恰大量以常量引用形态抛码
 * （如 {@code MiningTspController} 的 {@code new BizException(MiningErrors.RUN_NOT_FOUND, ...)}），
 * Errors 类的注册块可能永不执行，404 会静默退化 400。集中表在
 * {@code ErrorHttpStatus} 首次查表时一次性装配（常量值内联到本类，语义不变），
 * 无加载顺序脆弱性。
 *
 * <p><b>新域在此登记</b>：static 块加 {@code register(DomainErrors.XXX, Status.YYY)}
 * 一行（同一码多处登记取后写值——只在登记冲突时才会发生，视为配置错误人工排查）；
 * 未登记码缺省 400（TSP ValueError 语义，票 M3-01 起的全局缺省分支）。
 * 状态语义票号沿用各 Errors 类 javadoc（本表只登记归属，不复述领域语义）。
 */
public final class ErrorHttpStatus {

    /** client 不依赖 spring-web：自持状态枚举（覆盖既有映射全集），adapter 侧映射 {@code HttpStatus}。 */
    public enum Status {
        BAD_REQUEST(400),
        UNAUTHORIZED(401),
        FORBIDDEN(403),
        NOT_FOUND(404),
        CONFLICT(409),
        TOO_MANY_REQUESTS(429);

        public final int code;

        Status(int code) {
            this.code = code;
        }
    }

    private static final Map<String, Status> REGISTRY = new ConcurrentHashMap<>();

    /**
     * M94 跨域通用参数非法码（无业务域归属——各域自己的入参校验码仍用域码）。
     * 用于「形状就不对」的入参（如 symbol 不是 thscode），与「值不合法但形状
     * 对」的域内校验（KLINE-001 / LEVELS-002 等）区分。
     */
    public static final String PARAM_INVALID = "PARAM-INVALID";

    static {
        // ── 凭证类 → 401（票 M2 auth）──
        register(AuthErrors.CREDENTIALS_INVALID, Status.UNAUTHORIZED);
        register(AuthErrors.ACCOUNT_LOCKED, Status.UNAUTHORIZED);
        // ── App token 认证（M10a 票01，§11.5）：登录拒/refresh 失效 → 401，
        //    请求形状不合法 → 400（refresh 无效不区分轮换重放/吊销，防凭据状态泄露）──
        register(AuthTokenErrors.LOGIN_INVALID, Status.UNAUTHORIZED);
        register(AuthTokenErrors.REFRESH_INVALID, Status.UNAUTHORIZED);
        register(AuthTokenErrors.SCHEMA_INVALID, Status.BAD_REQUEST);
        // ── 路径定位不存在 → 404（票 M3-01 watchlist KeyError；票 M3-04 alerts 按 ts 删未命中；
        //    票 M4.5-04 挖掘 run 不存在/非当前用户——隔离谓词同 404 不泄露存在性；
        //    票 M5-03 AI 日报报告不存在——系统级产物 id 定位无行 404；
        //    票 M6-04 研究会话不存在/非当前用户——同隔离谓词）──
        register(WatchlistErrors.SYMBOL_NOT_FOUND, Status.NOT_FOUND);
        register(WatchlistErrors.GROUP_NOT_FOUND, Status.NOT_FOUND);
        register(AlertErrors.ALERT_NOT_FOUND, Status.NOT_FOUND);
        register(MiningErrors.RUN_NOT_FOUND, Status.NOT_FOUND);
        register(ReportErrors.REPORT_NOT_FOUND, Status.NOT_FOUND);
        register(AgentErrors.SESSION_NOT_FOUND, Status.NOT_FOUND);
        // ── 设置页新五页签 parity 面（api-tokens/import/definitions/pages）：
        //    空集页面按 id 定位不存在 → 404（SettingsTabsTspController）──
        register(SettingsPanelErrors.PANEL_NOT_FOUND, Status.NOT_FOUND);
        // ── 事件域（架构巡检 C4 归一：analyze 入口此前借 AGENT 码、detail 裸串
        //    EVT-NF 未登记退化 400——同语义两码两状态）──
        register(EventErrors.EVENT_NOT_FOUND, Status.NOT_FOUND);
        register(EventErrors.FORBIDDEN, Status.FORBIDDEN);
        register(EventErrors.SCHEMA_INVALID, Status.BAD_REQUEST);
        register(EventErrors.LLM_FAILED, Status.BAD_REQUEST);
        // ── 自定义信号归档/恢复（TSP v0.3.35 回移）：按 id 定位不存在 → 404
        //    （api/signals.py _set_archived HTTPException(404) 同语义）──
        register(SignalErrors.NOT_FOUND, Status.NOT_FOUND);
        // ── 策略池 v2（TSP v0.3.35 回移）：上游 KeyError → 404
        //    （api/strategy_pool.py remove/unarchive/discard/rename/delete 同语义）──
        register(StrategyPoolErrors.NOT_FOUND, Status.NOT_FOUND);
        // ── 知识库（§10.9 雏形）──
        register(KnowledgeErrors.FORBIDDEN, Status.FORBIDDEN);
        register(KnowledgeErrors.SCHEMA_INVALID, Status.BAD_REQUEST);
        // ── AI 助手（TSP custom/assistant 回移）：决策请求不存在/已过期 → 404
        //    （前端 store.ts 靠非 2xx 把确认卡置为 denied，返 200 会让卡片一直挂着）──
        register(AssistantErrors.ACTION_NOT_FOUND, Status.NOT_FOUND);
        register(AssistantErrors.QUOTA_EXCEEDED, Status.TOO_MANY_REQUESTS);
        // ── 策略守护（Guardian，.scratch/guardian/）：run 定位不存在/非当前用户
        //    → 404（隔离谓词同 MINING-NF 不泄露存在性）；全局单飞 → 409
        //    （上游 api/guardian.py「已有守护复验任务在运行」同语义）──
        register(GuardianErrors.RUN_NOT_FOUND, Status.NOT_FOUND);
        register(GuardianErrors.PROFILE_NOT_FOUND, Status.NOT_FOUND);
        register(GuardianErrors.ACTIVE_RUN_EXISTS, Status.CONFLICT);
        // M107：全局单份池（档案/组合/五键配置）的写面收敛 ADMIN —— 非 ADMIN
        // 同 EVT-403 / KNOW-403 先例回 403（读面保持登录即可）
        register(GuardianErrors.FORBIDDEN, Status.FORBIDDEN);
        // ── 分钟缺口补拉（KlineTspController repair_minute_gaps）：档位无分钟K能力 → 403
        //    （上游 _minute_allowed HTTPException(403) 同语义）；补拉任务单飞行冲突 → 409
        //    （上游「已有数据任务正在运行」同语义）──
        register("KLINE-403", Status.FORBIDDEN);
        register("KLINE-409", Status.CONFLICT);
        // ── 策略域组合删除依赖引用（StrategyTspController delete）：被其他组合
        //    引用 → 409（上游 find_dependents HTTPException(409) 同语义）──
        register("STRATEGY-409", Status.CONFLICT);
        // ── 数据完整性修补（DataIntegrityTspController repair）：报告已变化 → 409
        //    （上游「自检报告已变化, 请重新自检后再修补」同语义）；日K能力缺失 → 403
        //    （上游「当前日K数据源不可用」同语义）──
        register("INTEGRITY-409", Status.CONFLICT);
        register("INTEGRITY-403", Status.FORBIDDEN);
        // ── 模拟盘（Paper，.scratch/paper/）：账户/规则按 id 定位空集 → 404
        //    （上游 api/paper.py delete_account/auto_rules miss 同语义）；
        //    冻结/撤单 miss/参数非法沿上游 400 缺省，不登记 ──
        register(PaperErrors.ACCOUNT_NOT_FOUND, Status.NOT_FOUND);
        register(PaperErrors.RULE_NOT_FOUND, Status.NOT_FOUND);
        // ── 执行通道（paper-execution，.scratch/paper-exec/）：域冲突 409
        //    （上游 ValueError 同语义）。503（执行器未就绪）由控制器以
        //    ResponseEntity 直回，不经 BizException 面（BacktestTsp 501 先例）──
        register(PaperErrors.EXEC_CONFLICT, Status.CONFLICT);
        // ── 任务注册表（TSP task_registry.py 回移）：按 id 定位不存在 → 404
        //    （前端 taskRegistry.ts 对任何失败都 catch 降级，但语义仍应准确）──
        register("TASK-404", Status.NOT_FOUND);
        // ── 数据源插件包管理（source-packages/{}/manage）：空集定位 → 404
        //    （与 extension-packages/{id}/manage 的 panelNotFound 同语义）──
        register("SOURCE-PKG-404", Status.NOT_FOUND);
        // ── 冲突 → 409（票 M3-08 批次托管规则改删——TSP monitor_rules.py 409 同语义；
        //    票 M4.5-05 挖掘候选发布达标门不过 409）──
        register(MonitorErrors.LOT_CUSTODY, Status.CONFLICT);
        register(MiningErrors.GATE_NOT_QUALIFIED, Status.CONFLICT);
        // ── 配额触达 → 429（票 M4-03 回测 per-user 日配额/并发上限；
        //    票 M4.5-03 挖掘日配额/单用户并发 1）──
        register(BacktestErrors.QUOTA_EXCEEDED, Status.TOO_MANY_REQUESTS);
        register(BacktestErrors.RUN_NOT_FOUND, Status.NOT_FOUND);
        register(MiningErrors.QUOTA_EXCEEDED, Status.TOO_MANY_REQUESTS);
        // ── 事件路由删除（M111）：本人名下无该 event_type 路由 → 404
        //    （与渠道 DELETE 的 NOTIFY-003 同族语义；400 缺省会让「删一个不存在的
        //    路由」看起来像参数错误，前端无法区分「已删过」与「写错了」）──
        register(NotifyErrors.ROUTE_NOT_FOUND, Status.NOT_FOUND);
        // Llm/DataSource/Track/Notify/Lot 全家族码均为 400 缺省面，无需登记
        //（各域 not-found 契约偏离 TSP 回 400，票 M3-08/M4-09 javadoc 已述）。
        // ── M94：跨域通用入参非法（symbol 形状不符等）→ 400 ──
        // 缺省分支本就 400；显式登记是为了让「这是有意的语义」可见——这些码由
        // 控制器边界主动抛出，替代此前领域层 IAE 冒到 500 的路径。
        register(PARAM_INVALID, Status.BAD_REQUEST);
    }

    private ErrorHttpStatus() {
    }

    /** 登记错误码的状态归属（同码重复登记取后写值——配置错误人工排查口径）。 */
    public static void register(String errorCode, Status status) {
        Objects.requireNonNull(errorCode, "errorCode");
        Objects.requireNonNull(status, "status");
        REGISTRY.put(errorCode, status);
    }

    /** 查询状态归属；未登记码缺省 400（TSP ValueError 语义）。 */
    public static Status of(String errorCode) {
        return errorCode == null ? Status.BAD_REQUEST : REGISTRY.getOrDefault(errorCode, Status.BAD_REQUEST);
    }
}
