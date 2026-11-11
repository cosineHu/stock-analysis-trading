package com.cosine.stock.app.ai.assistant;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

/**
 * 动作确认闸门（TSP {@code app/custom/assistant/actions.py} 对偶）：写操作/重计算
 * 先经用户点按确认再执行。
 *
 * <p>对话流发 {@code action_confirm} 事件后在此挂起等待；前端确认卡 POST
 * {@code /actions/{call_id}/decision} 唤醒。进程内注册表足矣——对话流与决策端点
 * 在同一 JVM（与上游 "无跨进程/持久化需求" 同判断）。
 *
 * <p><b>三态分开回填</b>：{@code approved} / {@code denied}（用户点了取消）/
 * {@code expired}（超时没人点）。后两者都不执行，但回给模型的说法必须不同——
 * 把「没人点」说成「用户拒绝」会让模型以为用户明确反对该操作，进而改变后续策略。
 *
 * <p>容量纪律：挂起条目超 {@value #MAX_PENDING} 时按最旧丢弃（视为 expired），
 * 防注册表无界增长（客户端断连后等待方消失，条目会残留到超时清扫）。
 */
public class PendingActions {

    public static final String APPROVED = "approved";
    public static final String DENIED = "denied";
    public static final String EXPIRED = "expired";

    /** 与上游一致：120 秒内未确认自动取消。 */
    public static final int DEFAULT_TIMEOUT_SECONDS = 120;
    static final int MAX_PENDING = 100;

    /** 一条挂起中的决策请求。 */
    public static final class Pending {
        private final String callId;
        private final String name;
        private final Map<String, Object> args;
        private final long createdAtNanos;
        private final CompletableFuture<String> decision = new CompletableFuture<>();

        Pending(String callId, String name, Map<String, Object> args, long createdAtNanos) {
            this.callId = callId;
            this.name = name;
            this.args = args == null ? Map.of() : Map.copyOf(args);
            this.createdAtNanos = createdAtNanos;
        }

        public String callId() {
            return callId;
        }

        public String name() {
            return name;
        }

        public Map<String, Object> args() {
            return args;
        }

        String decision() {
            return decision.getNow(null);
        }
    }

    private final Map<String, Pending> pending = new LinkedHashMap<>();   // LinkedHashMap + 同步 = 保插入序
    private final LongSupplier nanoClock;
    private final int timeoutSeconds;

    public PendingActions() {
        this(DEFAULT_TIMEOUT_SECONDS, System::nanoTime);
    }

    /** 可注入时钟与超时的构造（单测用假时钟免真等待）。 */
    public PendingActions(int timeoutSeconds, LongSupplier nanoClock) {
        this.timeoutSeconds = timeoutSeconds;
        this.nanoClock = nanoClock;
    }

    public int timeoutSeconds() {
        return timeoutSeconds;
    }

    /** 注册一条待决策动作；顺手清扫超时残留并按上限丢最旧。 */
    public synchronized Pending register(String callId, String name, Map<String, Object> args) {
        sweepExpired();
        Pending action = new Pending(callId, name, args, nanoClock.getAsLong());
        pending.put(callId, action);
        int overflow = pending.size() - MAX_PENDING;
        if (overflow > 0) {
            for (String staleId : new ArrayList<>(pending.keySet()).subList(0, overflow)) {
                Pending stale = pending.remove(staleId);
                if (stale != null) {
                    stale.decision.complete(EXPIRED);
                }
            }
        }
        return action;
    }

    /**
     * 决策端点调用：{@code approved}/{@code denied}。条目不存在或已被清扫 → null
     * （调用方据此回 404——前端收到非 2xx 会把确认卡置为 denied）。
     */
    public synchronized String resolve(String callId, boolean approve) {
        Pending action = pending.remove(callId);
        if (action == null) {
            return null;
        }
        String verdict = approve ? APPROVED : DENIED;
        action.decision.complete(verdict);
        return verdict;
    }

    /**
     * 阻塞至确认/拒绝/超时。超时同时把条目从注册表摘除（等待方已走，留着无用）。
     *
     * @return {@link #APPROVED} / {@link #DENIED} / {@link #EXPIRED}
     */
    public String await(Pending action) {
        try {
            return action.decision.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            synchronized (this) {
                pending.remove(action.callId());
            }
            return EXPIRED;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            synchronized (this) {
                pending.remove(action.callId());
            }
            return EXPIRED;
        } catch (Exception e) {
            return EXPIRED;
        }
    }

    /** 当前挂起条数（单测/观测用）。 */
    public synchronized int size() {
        return pending.size();
    }

    /** 清扫早已超时但等待方已消失的条目（客户端断连后 await 不再被调用）。 */
    private void sweepExpired() {
        long now = nanoClock.getAsLong();
        long limitNanos = TimeUnit.SECONDS.toNanos(timeoutSeconds + 60L);
        List<String> stale = new ArrayList<>();
        for (Map.Entry<String, Pending> entry : pending.entrySet()) {
            if (now - entry.getValue().createdAtNanos > limitNanos) {
                stale.add(entry.getKey());
            }
        }
        for (String id : stale) {
            Pending action = pending.remove(id);
            if (action != null) {
                action.decision.complete(EXPIRED);
            }
        }
    }

    /** 未过期条目的快照（观测/诊断用，不暴露可变引用）。 */
    public synchronized Map<String, String> names() {
        Map<String, String> out = new LinkedHashMap<>();
        pending.forEach((id, action) -> out.put(id, action.name()));
        return out;
    }
}
