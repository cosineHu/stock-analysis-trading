package com.cosine.stock.app.paper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 执行通道绑定面（票02；对偶上游 service.py :100-212）：preview / bind /
 * setEnabled / get / list / _check_account。绑定把一份冻结快照落到独立
 * paper 账户（零持仓零挂单 + 外来订单检查 + legacy 规则接管 + 费率一致性），
 * 全部前置不过 → 409；绑定成功后信号评估只认快照与 revision。
 */
@Component
public class PaperExecutionServiceExe {

    private static final Logger log = LoggerFactory.getLogger(PaperExecutionServiceExe.class);
    /** 订单 source 前缀（上游 service.py:20 PREFIX 逐字）。 */
    public static final String ORDER_SOURCE_PREFIX = "strategy-exec:";

    private final PaperExecutionStore store;
    private final PaperExecutionSnapshotExe snapshots;
    private final PaperAccountStore accounts;
    private final PaperAutoRuleExe autoRules;

    public PaperExecutionServiceExe(PaperExecutionStore store,
                                    PaperExecutionSnapshotExe snapshots,
                                    PaperAccountStore accounts, PaperAutoRuleExe autoRules) {
        this.store = store;
        this.snapshots = snapshots;
        this.accounts = accounts;
        this.autoRules = autoRules;
    }

    /** preview：只读（不落任何状态）；current-strategy 形态（无 config）继承账户资金面。 */
    public Map<String, Object> preview(long userId, String accountId, Map<String, Object> source) {
        Map<String, Object> acc = accounts.findAccount(userId, accountId).orElse(null);
        boolean currentStrategy = source.get("config") == null;
        var frozen = snapshots.freeze(source, currentStrategy ? acc : null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("snapshot", frozen.snapshot());
        out.put("revision", frozen.revision());
        out.put("differences", PaperExecutionSnapshotExe.DIFFERENCES);
        return out;
    }

    /**
     * bind（上游 :120-182 逐条）：revision 复核 → 前置全闸 → 费用一致性 →
     * 新状态 waiting → legacy 规则禁用 + 空账户费率同步 → 事务回滚。
     */
    public Map<String, Object> bind(long userId, String accountId, Map<String, Object> source,
                                    String revision, boolean disableLegacy) {
        ReentrantLock lock = accounts.lockFor(userId, accountId);
        lock.lock();
        try {
            var preview = preview(userId, accountId, source);
            if (!preview.get("revision").equals(revision)) {
                throw PaperExecutionStore.domainError("策略或依赖在预览后发生变化，请重新预览");
            }
            Map<String, Object> snapshot = cast(preview.get("snapshot"));
            Map<String, Object> acc = requireActiveAccount(userId, accountId);

            // 前置：零持仓 / 零挂单 / 外来订单 / legacy 规则（:133-143）
            var positions = accounts.loadPositions(userId, accountId)
                    .map(doc -> doc.get("positions") instanceof Map<?, ?> p ? p : Map.of())
                    .orElse(Map.of());
            int holdings = 0;
            for (Object p : positions.values()) {
                if (p instanceof Map<?, ?> m && PaperLedger.num(m.get("qty")) > 0) {
                    holdings++;
                }
            }
            var orders = accounts.listOrders(userId, accountId);
            int pending = 0;
            for (Map<String, Object> o : orders) {
                if ("pending".equals(o.get("status"))) {
                    pending++;
                }
            }
            if (holdings > 0 || pending > 0) {
                throw PaperExecutionStore.domainError(
                        "为避免混用策略，请使用没有持仓和待成交委托的独立账户");
            }
            for (Map<String, Object> o : orders) {
                if (!String.valueOf(o.get("source")).startsWith(ORDER_SOURCE_PREFIX)) {
                    throw PaperExecutionStore.domainError("账户存在其他来源的历史委托，请新建独立账户绑定");
                }
            }
            List<Map<String, Object>> enabledRules = autoRules.listRules(userId, accountId, true);
            if (!enabledRules.isEmpty() && !disableLegacy) {
                throw PaperExecutionStore.domainError("存在启用的旧跟单规则，请确认停用后再绑定");
            }

            // 费用/本金一致性（:146-151）
            Map<String, Object> fees = cast(snapshot.get("fees"));
            Map<String, Object> accBefore = new LinkedHashMap<>(acc);
            boolean hasOrders = !orders.isEmpty();
            if (hasOrders && (PaperLedger.num(acc.get("commission_pct")) != PaperLedger.num(fees.get("commission_pct"))
                    || PaperLedger.num(acc.get("stamp_tax_pct")) != PaperLedger.num(fees.get("stamp_tax_pct"))
                    || PaperLedger.num(acc.get("slippage_bps")) != PaperLedger.num(fees.get("slippage_bps")))) {
                throw PaperExecutionStore.domainError("账户已有成交记录且费用与新快照不同，请新建账户");
            }
            double initial = PaperLedger.num(acc.get("initial_cash"));
            double expected = PaperLedger.num(snapshot.get("initial_capital"));
            if (Math.abs(initial - expected) > 0.01) {
                throw PaperExecutionStore.domainError("账户初始资金与回测配置不一致（需 " + expected
                        + "），请使用同本金账户");
            }

            // 新状态（:152-165）——同账户重绑保留 last_bar/events
            Map<String, Object> previous = store.load(userId, accountId).orElse(null);
            Map<String, Object> state = new LinkedHashMap<>();
            state.put("version", PaperExecutionStore.STATE_VERSION);
            state.put("account", accountId);
            state.put("snapshot", snapshot);
            state.put("revision", revision);
            state.put("enabled", true);
            state.put("status", "waiting");
            state.put("message", "等待当日收盘数据确认");
            state.put("bound_at", PaperRules.cnNowIso());
            state.put("last_bar", previous != null ? previous.get("last_bar") : null);
            state.put("events", previous != null && previous.get("events") instanceof List<?> ev
                    ? new java.util.ArrayList<>(ev) : new java.util.ArrayList<>());
            state.put("risk", new LinkedHashMap<>());
            state.put("exits", new LinkedHashMap<>());

            // 事务面：legacy 规则禁用 + 空账户费率同步；任一异常全量回滚（:166-181）
            List<String> disabledRules = new java.util.ArrayList<>();
            try {
                for (Map<String, Object> rule : enabledRules) {
                    autoRules.setEnabled(userId, accountId, String.valueOf(rule.get("id")), false);
                    disabledRules.add(String.valueOf(rule.get("id")));
                }
                if (!hasOrders) {
                    acc.put("commission_pct", PaperLedger.num(fees.get("commission_pct")));
                    acc.put("stamp_tax_pct", PaperLedger.num(fees.get("stamp_tax_pct")));
                    acc.put("slippage_bps", PaperLedger.num(fees.get("slippage_bps")));
                    accounts.saveAccount(userId, accountId, acc);
                }
                store.save(userId, accountId, state);
            } catch (RuntimeException e) {
                for (String ruleId : disabledRules) {
                    try {
                        autoRules.setEnabled(userId, accountId, ruleId, true);
                    } catch (RuntimeException ignored) {
                        log.warn("paper-execution bind rollback: rule re-enable failed {}", ruleId);
                    }
                }
                accounts.saveAccount(userId, accountId, accBefore);
                throw e;
            }
            return get(userId, accountId);
        } finally {
            lock.unlock();
        }
    }

    /** 启用/停用（:184-198）；启用前 revision + 账户检查复检。 */
    public Map<String, Object> setEnabled(long userId, String accountId, boolean enabled) {
        Map<String, Object> state = store.load(userId, accountId)
                .orElseThrow(() -> PaperExecutionStore.domainError("账户尚未绑定策略快照"));
        ReentrantLock lock = accounts.lockFor(userId, accountId);
        lock.lock();
        try {
            if (enabled) {
                snapshots.checkRevision(cast(state.get("snapshot")));
                checkAccount(userId, accountId, cast(state.get("snapshot")));
            }
            state.put("enabled", enabled);
            state.put("status", enabled ? "waiting" : "paused");
            state.put("message", enabled ? "等待下一次评估" : "跟单已暂停；已有委托仍由模拟仓处理");
            store.save(userId, accountId, state);
            return get(userId, accountId);
        } finally {
            lock.unlock();
        }
    }

    /** get：状态 + differences 注入（上游 :71）。 */
    public Map<String, Object> get(long userId, String accountId) {
        Map<String, Object> state = store.load(userId, accountId)
                .orElseThrow(() -> PaperExecutionStore.domainError("账户尚未绑定策略快照"));
        Map<String, Object> out = new LinkedHashMap<>(state);
        out.put("differences", PaperExecutionSnapshotExe.DIFFERENCES);
        return out;
    }

    /** list 绑定（bindings 行：account/name/enabled/status/message）。 */
    public List<Map<String, Object>> list(long userId) {
        List<Map<String, Object>> rows = new java.util.ArrayList<>();
        for (Map<String, Object> state : store.listAll(userId)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("account", state.get("account"));
            row.put("name", state.get("snapshot") instanceof Map<?, ?> s
                    ? ((Map<?, ?>) s).get("name") : null);
            row.put("enabled", state.get("enabled"));
            row.put("status", state.get("status"));
            row.put("message", state.get("message"));
            rows.add(row);
        }
        return rows;
    }

    /**
     * _check_account（:200-212）：active / legacy 规则 / 费率漂移 / 外来订单。
     * 返回账户（调用方继续用）；不过 → 域 409（tick 面转为 paused）。
     */
    public Map<String, Object> checkAccount(long userId, String accountId,
                                            Map<String, Object> snapshot) {
        Map<String, Object> acc = requireActiveAccount(userId, accountId);
        if (!autoRules.listRules(userId, accountId, true).isEmpty()) {
            throw PaperExecutionStore.domainError("检测到启用的旧跟单规则，请停用后恢复快照跟单");
        }
        Map<String, Object> fees = cast(snapshot.get("fees"));
        if (PaperLedger.num(acc.get("commission_pct")) != PaperLedger.num(fees.get("commission_pct"))
                || PaperLedger.num(acc.get("stamp_tax_pct")) != PaperLedger.num(fees.get("stamp_tax_pct"))
                || PaperLedger.num(acc.get("slippage_bps")) != PaperLedger.num(fees.get("slippage_bps"))) {
            throw PaperExecutionStore.domainError("模拟账户费用已改变，请恢复为快照费率后重新启用");
        }
        for (Map<String, Object> o : accounts.listOrders(userId, accountId)) {
            if (!String.valueOf(o.get("source")).startsWith(ORDER_SOURCE_PREFIX)) {
                throw PaperExecutionStore.domainError("检测到其他来源委托，已暂停；请使用独立策略账户");
            }
        }
        return acc;
    }

    private Map<String, Object> requireActiveAccount(long userId, String accountId) {
        Map<String, Object> acc = accounts.findAccount(userId, accountId)
                .orElseThrow(() -> PaperExecutionStore.domainError("请先创建或解冻模拟账户"));
        if (!"active".equals(String.valueOf(acc.get("status")))) {
            throw PaperExecutionStore.domainError("请先创建或解冻模拟账户");
        }
        return acc;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object value) {
        return (Map<String, Object>) value;
    }

    /** Optional 视图（tick 面区分「未绑定」与「已绑定」）。 */
    public Optional<Map<String, Object>> findBinding(long userId, String accountId) {
        return store.load(userId, accountId);
    }
}
