package com.cosine.stock.app.backtest;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.setting.executor.SettingResolveQryExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.exception.BacktestErrors;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 回测配额护栏（票 M4-03，spec「Job / SSE / 配额」节）：
 *
 * <ul>
 *   <li><b>per-user 日配额</b>：{@code quota.backtest.daily}（config_definitions 注册，
 *       Flyway V17；SettingResolveQryExe 配置链即时解析——改即生效）；当日发起的
 *       回测任务数超限 → 拒绝；</li>
 *   <li><b>单用户并发上限</b>：同时运行任务数 ≤ {@value #MAX_CONCURRENT_PER_USER}
 *       （进程内护栏常量；分布式互拖不在 M4 面）；</li>
 *   <li><b>拒绝形状</b>：{@code BACKTEST-QUOTA} 错误码经 GlobalExceptionHandler
 *       映射 429 + {detail}（契约超限形状）。</li>
 * </ul>
 *
 * <p>计数器为进程内内存态（按 user 键控的日计数 + 并发计数），随进程重启清零——
 * 一次性回测不落盘语义的配额同构（TSP heavy_job_limiter 同为进程内）。
 * userId 维度计数、username 维度进 job key（两把钥匙各自服务其闸口）。
 */
@Component
public class BacktestQuotaService {

    /** 配额配置键（config_definitions 注册，Flyway V17）。 */
    public static final String QUOTA_CONFIG_KEY = "quota.backtest.daily";

    /** 单用户并发回测上限（进程内护栏常量）。 */
    public static final int MAX_CONCURRENT_PER_USER = 2;

    /** 日配额触达错误码（GlobalExceptionHandler 映射 429）。 */
    public static final String ERR_QUOTA = BacktestErrors.QUOTA_EXCEEDED;

    private static final long DAY_EPOCH_MASK = 0xFFFFFFFF00000000L;

    private final SettingResolveQryExe settings;
    private final UserContextResolver users;
    /** user → (当日计数 | 当日 epochDay 高位打包)，AtomicLong 高 32 位存日期。 */
    private final ConcurrentHashMap<Long, AtomicLong> dailyCounters = new ConcurrentHashMap<>();
    /** user → 运行中任务数（job 终态时回吐）。 */
    private final ConcurrentHashMap<Long, AtomicInteger> runningCounters = new ConcurrentHashMap<>();

    public BacktestQuotaService(SettingResolveQryExe settings, UserContextResolver users) {
        this.settings = settings;
        this.users = users;
    }

    /** 日配额上限（配置链即时解析；未注册/不可解析 → 缺省 {@value #DEFAULT_DAILY_QUOTA}）。 */
    public int dailyLimit(long userId) {
        try {
            String value = settings.resolve(userId, QUOTA_CONFIG_KEY).value();
            return Integer.parseInt(value.trim());
        } catch (Exception e) {
            return DEFAULT_DAILY_QUOTA;
        }
    }

    static final int DEFAULT_DAILY_QUOTA = 10;

    /**
     * 任务启动闸：日配额未超且并发未满 → 计数占位；否则 429（BizException ERR_QUOTA）。
     *
     * @return 并发槽句柄（任务终态时必须 {@link ReleaseHandle#release()}）
     */
    public ReleaseHandle acquire(long userId) {
        int limit = dailyLimit(userId);
        // M60 留痕（M52 裁定同款）：配额「按日切窗口」计数——UTC/北京日切换的
        // 8h 窗口内计数归属哪一日是窗口定义的一部分，非数据日期缺省，不跟 cnToday()
        long today = LocalDate.now().toEpochDay();
        AtomicLong counter = dailyCounters.computeIfAbsent(userId, k -> new AtomicLong());
        long packed = counter.updateAndGet(current -> resetIfStale(current, today));
        long used = packed & ~DAY_EPOCH_MASK;
        if (used >= limit) {
            throw new BizException(ERR_QUOTA,
                    "回测日配额已用尽（" + used + "/" + limit + "），明日恢复或联系管理员调整 quota.backtest.daily");
        }
        if (!counter.compareAndSet(packed, pack(today, used + 1))) {
            // 并发竞争：重试一次即成功或超限（单用户自竞争场景，无需循环）
            packed = counter.updateAndGet(current -> resetIfStale(current, today));
            used = packed & ~DAY_EPOCH_MASK;
            if (used >= limit || !counter.compareAndSet(packed, pack(today, used + 1))) {
                throw new BizException(ERR_QUOTA,
                        "回测日配额已用尽（" + used + "/" + limit + "），明日恢复或联系管理员调整 quota.backtest.daily");
            }
        }
        AtomicInteger running = runningCounters.computeIfAbsent(userId, k -> new AtomicInteger());
        if (running.incrementAndGet() > MAX_CONCURRENT_PER_USER) {
            running.decrementAndGet();
            counter.decrementAndGet(); // 回吐日配额占位
            throw new BizException(ERR_QUOTA,
                    "并发回测任务已达上限（" + MAX_CONCURRENT_PER_USER + "），请等待运行中的任务完成或取消");
        }
        return () -> {
            running.decrementAndGet();
        };
    }

    /** /api/backtest/status 配额面板（触达可见，不产生告警噪音）。 */
    public Map<String, Object> snapshot(long userId) {
        // M60 留痕（M52 裁定同款）：配额「按日切窗口」计数——UTC/北京日切换的
        // 8h 窗口内计数归属哪一日是窗口定义的一部分，非数据日期缺省，不跟 cnToday()
        long today = LocalDate.now().toEpochDay();
        AtomicLong counter = dailyCounters.get(userId);
        long used = counter == null ? 0 : resetIfStale(counter.get(), today) & ~DAY_EPOCH_MASK;
        int limit = dailyLimit(userId);
        AtomicInteger running = runningCounters.get(userId);
        int runningNow = running == null ? 0 : running.get();
        return Map.of(
                "daily_limit", limit,
                "used_today", used,
                "remaining", Math.max(limit - used, 0),
                "running", runningNow,
                "max_concurrent", MAX_CONCURRENT_PER_USER);
    }

    /** 并发槽句柄（try-with-resources 友好）。 */
    @FunctionalInterface
    public interface ReleaseHandle extends AutoCloseable {
        void release();

        @Override
        default void close() {
            release();
        }
    }

    /** userId（/status 面板用；username → job key 由调用方另行解析）。 */
    public long currentUserId() {
        return users.currentUserId();
    }

    private static long resetIfStale(long packed, long today) {
        return (packed >>> 32) == today ? packed : pack(today, 0);
    }

    private static long pack(long today, long used) {
        return (today << 32) | used;
    }
}
