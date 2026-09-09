package com.cosine.stock.infrastructure.storage.mining;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 挖掘周度调度配置（票 M4.5 遗留顺路；V23 单行表，系统级——区别 config_definitions
 * 的用户级 scope，周度自动挖掘是全系统任务）。TSP preferences 的
 * get/set_mining_schedule 持久面对偶：GET /config 读回、PATCH /config 三键
 * upsert。**调度器消费面未实现**（票05 裁量，V23 头注）——enabled=true 保存后
 * 不自动发起。
 */
@Repository
public class MiningScheduleRepository {

    /** 默认形状（表 INSERT 种子同值；TSP get_mining_schedule 缺省对齐）。 */
    public static final boolean DEFAULT_ENABLED = false;
    public static final int DEFAULT_WEEKDAY = 4;
    public static final String DEFAULT_BUDGET_PROFILE = "balanced";

    private final JdbcTemplate jdbc;

    public MiningScheduleRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 读回三键（单行表恒有一行——V23 种子；缺行兜底默认）。 */
    public Map<String, Object> load() {
        return jdbc.query("""
                SELECT enabled, weekday, budget_profile FROM mining_schedule WHERE id = 1
                """, rs -> {
            if (!rs.next()) {
                return defaults();
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("mining_schedule_enabled", rs.getBoolean("enabled"));
            out.put("mining_schedule_weekday", rs.getInt("weekday"));
            out.put("mining_schedule_budget_profile", rs.getString("budget_profile"));
            return out;
        });
    }

    /** 三键 upsert（PATCH 已校验域；部分键以现值补齐由调用方合并）。 */
    public void save(boolean enabled, int weekday, String budgetProfile) {
        jdbc.update("""
                UPDATE mining_schedule
                   SET enabled = ?, weekday = ?, budget_profile = ?, updated_at = now()
                 WHERE id = 1
                """, enabled, weekday, budgetProfile);
    }

    /**
     * 周度触发留痕（票 M5-04，V25 列）：最近一次调度成功发起挖掘的日期；
     * null/缺行 = 从未触发。只承载「当日窗口内已触发」判定，不记历史序列。
     */
    public Optional<LocalDate> lastTriggeredDate() {
        return jdbc.query(
                        "SELECT last_triggered_date FROM mining_schedule WHERE id = 1",
                        (rs, i) -> rs.getObject("last_triggered_date", LocalDate.class))
                .stream().filter(Objects::nonNull).findFirst();
    }

    /** 触发留痕回写（调度成功发起后调用；幂等覆盖写同日值）。 */
    public void markTriggered(LocalDate date) {
        jdbc.update("""
                UPDATE mining_schedule
                   SET last_triggered_date = ?, updated_at = now()
                 WHERE id = 1
                """, date);
    }

    private static Map<String, Object> defaults() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mining_schedule_enabled", DEFAULT_ENABLED);
        out.put("mining_schedule_weekday", DEFAULT_WEEKDAY);
        out.put("mining_schedule_budget_profile", DEFAULT_BUDGET_PROFILE);
        return out;
    }
}
