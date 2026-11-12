package com.cosine.stock.app.guardian;

import com.cosine.stock.app.setting.executor.SettingResolveQryExe;
import com.cosine.stock.infrastructure.storage.setting.UserConfigValueRepository;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 守护配置读写（GET/PATCH /api/backtest/guardian/config 对偶）：5 键注册于
 * config_definitions（V37，SYSTEM scope——上游存全局 preferences.json 的
 * 同语义），解析走 SettingResolveQryExe 即时链（改即生效），写入落 SYSTEM
 * 层覆盖行。校验/合并/联动重置全部在纯核 {@link GuardianConfigRules}。
 */
@Component
public class GuardianConfigExe {

    static final String KEY_ENABLED = "guardian.schedule_enabled";
    static final String KEY_WATCH = "guardian.watch_pct";
    static final String KEY_RETIRE = "guardian.retire_pct";
    static final String KEY_K_MAX = "guardian.k_max";
    static final String KEY_SLOT_LIMIT = "guardian.lab_mined_slot_limit";

    private final SettingResolveQryExe settings;

    public GuardianConfigExe(SettingResolveQryExe settings) {
        this.settings = settings;
    }

    /** GET /config：全量 5 键（snake 契约键，前端 GuardianConfig 类型镜像）。 */
    public Map<String, Object> current() {
        return load().toMap();
    }

    /** PATCH /config：局部合并 + fail-closed 校验 + 联动重置；只写变化键。 */
    public Map<String, Object> patch(Map<String, Object> body) {
        GuardianConfigRules.GuardianConfig current = load();
        GuardianConfigRules.Result result = GuardianConfigRules.patch(current, body);
        GuardianConfigRules.GuardianConfig merged = result.config();
        if (result.changedKeys().contains("guardian_schedule_enabled")) {
            settings.setUserValue(UserConfigValueRepository.SYSTEM_USER_ID, KEY_ENABLED,
                    String.valueOf(merged.scheduleEnabled()));
        }
        if (result.changedKeys().contains("guardian_watch_pct")) {
            settings.setUserValue(UserConfigValueRepository.SYSTEM_USER_ID, KEY_WATCH,
                    String.valueOf(merged.watchPct()));
        }
        if (result.changedKeys().contains("guardian_retire_pct")) {
            settings.setUserValue(UserConfigValueRepository.SYSTEM_USER_ID, KEY_RETIRE,
                    String.valueOf(merged.retirePct()));
        }
        if (result.changedKeys().contains("guardian_k_max")) {
            settings.setUserValue(UserConfigValueRepository.SYSTEM_USER_ID, KEY_K_MAX,
                    String.valueOf(merged.kMax()));
        }
        if (result.changedKeys().contains("guardian_lab_mined_slot_limit")) {
            settings.setUserValue(UserConfigValueRepository.SYSTEM_USER_ID, KEY_SLOT_LIMIT,
                    String.valueOf(merged.labMinedSlotLimit()));
        }
        return merged.toMap();
    }

    /** 供调度器/复验面读取的强类型视图（读取面走 normalize 兜底联动重置）。 */
    public GuardianConfigRules.GuardianConfig load() {
        boolean enabled = Boolean.parseBoolean(resolve(KEY_ENABLED));
        double watch = Double.parseDouble(resolve(KEY_WATCH));
        double retire = Double.parseDouble(resolve(KEY_RETIRE));
        int kMax = Integer.parseInt(resolve(KEY_K_MAX).trim());
        int slot = Integer.parseInt(resolve(KEY_SLOT_LIMIT).trim());
        return GuardianConfigRules.normalize(new GuardianConfigRules.GuardianConfig(
                enabled, watch, retire, kMax, slot));
    }

    /** SYSTEM 层解析（守护配置为全局单份，不携带用户覆盖层）。 */
    public String resolve(String configKey) {
        return settings.resolve(UserConfigValueRepository.SYSTEM_USER_ID, configKey).value();
    }
}
