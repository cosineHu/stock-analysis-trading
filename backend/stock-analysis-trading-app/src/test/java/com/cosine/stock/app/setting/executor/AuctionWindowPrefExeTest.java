package com.cosine.stock.app.setting.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.setting.executor.SettingResolveQryExe.Resolved;
import com.cosine.stock.infrastructure.storage.setting.UserConfigValueRepository;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 竞价评估窗系统级偏好（M155，上游 auction-strategy-window 契约）：SYSTEM 层
 * 三键读改（读 fail-safe 回退部署缺省、写 HH:MM/HH:MM:SS 归一 + 非法 400）、
 * 局部合并（只更新传入键）、GET 五键形状。SettingResolveQryExe 内存桩
 * （resolve/setUserValue 两缝，不启 DB）。
 */
class AuctionWindowPrefExeTest {

    /** 内存版解析链：registry 缺省 + SYSTEM 覆盖两语义。 */
    private static final class FakeSettings extends SettingResolveQryExe {
        final Map<String, String> overrides = new HashMap<>();

        FakeSettings() {
            super(null, null, null);
        }

        @Override
        public Resolved resolve(long userId, String configKey) {
            String key = configKey;
            String value = overrides.get(key);
            if (value == null) {
                value = switch (key) {
                    case AuctionWindowPrefExe.KEY_ENABLED -> "true";
                    case AuctionWindowPrefExe.KEY_START -> "09:15:00";
                    case AuctionWindowPrefExe.KEY_END -> "09:30:00";
                    default -> throw new BizException("CFG-001", "未注册: " + key);
                };
            }
            return new Resolved(value, "registry_default");
        }

        @Override
        public void setUserValue(long userId, String configKey, String rawValue) {
            overrides.put(configKey, rawValue);
        }
    }

    private FakeSettings settings;
    private AuctionWindowPrefExe exe;

    @BeforeEach
    void setUp() {
        settings = new FakeSettings();
        exe = new AuctionWindowPrefExe(settings, "09:15", "09:30");
    }

    @Test
    void defaultsMirrorDeploymentWindow() {
        Map<String, Object> body = exe.current();
        assertThat(body).containsEntry("enabled", true)
                .containsEntry("start", "09:15:00")
                .containsEntry("end", "09:30:00")
                .containsEntry("default_start", "09:15:00")
                .containsEntry("default_end", "09:30:00");
    }

    @Test
    void updateNormalizesClockAndMergesPartially() {
        // HH:MM 归一 HH:MM:SS（上游 _norm_clock 写面同义）
        var r1 = exe.update(Map.of("start", "09:26"));
        assertThat(r1).containsEntry("start", "09:26:00").containsEntry("end", "09:30:00");
        // 只更新传入键（PATCH 语义）：end 不被写成缺省
        var r2 = exe.update(Map.of("end", "09:28:30"));
        assertThat(r2).containsEntry("start", "09:26:00").containsEntry("end", "09:28:30");
        // 启停
        var r3 = exe.update(Map.of("enabled", false));
        assertThat(r3).containsEntry("enabled", false);
        assertThat(settings.overrides).containsEntry(AuctionWindowPrefExe.KEY_ENABLED, "false");
    }

    @Test
    void updateRejectsIllegalClockFailClosed() {
        assertThatThrownBy(() -> exe.update(Map.of("start", "9点30")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("HH:MM");
        assertThatThrownBy(() -> exe.update(Map.of("end", "25:00:00")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("HH:MM");
        assertThatThrownBy(() -> exe.update(Map.of("enabled", "yes")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("布尔");
        // fail-closed：拒绝路径不留半截写入
        assertThat(settings.overrides).isEmpty();
    }

    @Test
    void effectiveFallsBackToDeploymentDefaultsOnCorruptValues() {
        settings.overrides.put(AuctionWindowPrefExe.KEY_START, "not-a-clock");
        settings.overrides.put(AuctionWindowPrefExe.KEY_END, "");
        var w = exe.effective();
        assertThat(w.start().toString()).isEqualTo("09:15");   // 部署缺省兜底
        assertThat(w.end().toString()).isEqualTo("09:30");
    }
}
