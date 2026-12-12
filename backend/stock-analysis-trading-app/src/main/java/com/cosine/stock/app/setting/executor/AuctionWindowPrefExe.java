package com.cosine.stock.app.setting.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.infrastructure.storage.setting.UserConfigValueRepository;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 竞价评估窗系统级偏好（M155，上游 839152899 auction-strategy-window 同名契约的
 * 本仓语义映射）：三键注册 config_definitions（V42，SYSTEM 层单份——上游存全局
 * preferences.json 的同语义），读走 {@link SettingResolveQryExe} 即时链（改即
 * 生效），写落 SYSTEM 层覆盖行。
 *
 * <p>上游语义 = 「盘前竞价策略评估窗」（窗口内只评 strategy 规则）；本仓
 * strategy 规则吃竞价定型盘需当日合成 enriched 面（结构性未建，补记二百三十五
 * 登记）→ 三键驱动<b>竞价落定轮</b>（price/ladder × 竞价数据）的启停与起止。
 * "数据源定型时刻会变（2026-11 之前 9:24 就有数据，之后要到 9:25 才填充），
 * 做成可配置而非写死"（上游提交原话）的价值保留。
 *
 * <p>时刻形状：GET 归一输出 HH:MM:SS；PUT 收 HH:MM/HH:MM:SS（非法 400
 * PREF-002 fail-closed，上游写面 422 同义；读面非法值回退部署缺省——上游
 * {@code _norm_clock} 同语义）。缺省窗沿用本仓部署缺省 09:15:00–09:30:00
 * （未采上游 09:25:30 缺省：静默收窄既有竞价轮属行为回归，偏差登记）。
 */
@Component
public class AuctionWindowPrefExe {

    static final String KEY_ENABLED = "auction.window_enabled";
    static final String KEY_START = "auction.window_start";
    static final String KEY_END = "auction.window_end";

    private static final DateTimeFormatter CLOCK_OUT = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final SettingResolveQryExe settings;
    private final String defaultStart;
    private final String defaultEnd;

    public AuctionWindowPrefExe(SettingResolveQryExe settings,
                                @Value("${app.screener.ladder.auction-window-start:09:15}")
                                String defaultStart,
                                @Value("${app.screener.ladder.auction-window-end:09:30}")
                                String defaultEnd) {
        this.settings = settings;
        this.defaultStart = defaultStart;
        this.defaultEnd = defaultEnd;
    }

    /** 强类型窗（调度面消费）：enabled + start/end + 部署缺省文本（HH:MM:SS）。 */
    public record Window(boolean enabled, LocalTime start, LocalTime end,
                         String defaultStart, String defaultEnd) {
    }

    /** 生效窗（fail-safe：非法存储值回退部署缺省，上游读面同语义）。 */
    public Window effective() {
        long system = UserConfigValueRepository.SYSTEM_USER_ID;
        boolean enabled = !"false".equalsIgnoreCase(
                settings.resolve(system, KEY_ENABLED).value().trim());
        return new Window(enabled,
                parseClock(settings.resolve(system, KEY_START).value(), defaultStart),
                parseClock(settings.resolve(system, KEY_END).value(), defaultEnd),
                parseClock(defaultStart, "09:15").format(CLOCK_OUT),
                parseClock(defaultEnd, "09:30").format(CLOCK_OUT));
    }

    /** GET 响应（vendor api.ts auctionStrategyWindow 契约镜像）。 */
    public Map<String, Object> current() {
        Window w = effective();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", w.enabled());
        out.put("start", w.start().format(CLOCK_OUT));
        out.put("end", w.end().format(CLOCK_OUT));
        out.put("default_start", w.defaultStart());
        out.put("default_end", w.defaultEnd());
        return out;
    }

    /** PUT：局部合并（只更新传入键，PATCH 语义）；非法时刻 fail-closed 400。 */
    public Map<String, Object> update(Map<String, Object> body) {
        long system = UserConfigValueRepository.SYSTEM_USER_ID;
        if (body != null && body.containsKey("enabled")) {
            Object v = body.get("enabled");
            if (!(v instanceof Boolean b)) {
                throw new BizException(PreferenceWriteExe.BAD_SHAPE, "enabled 必须是布尔值");
            }
            settings.setUserValue(system, KEY_ENABLED, String.valueOf(b));
        }
        if (body != null && body.containsKey("start")) {
            settings.setUserValue(system, KEY_START, normalizeClockOr400(body.get("start"), "start"));
        }
        if (body != null && body.containsKey("end")) {
            settings.setUserValue(system, KEY_END, normalizeClockOr400(body.get("end"), "end"));
        }
        Window w = effective();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", w.enabled());
        out.put("start", w.start().format(CLOCK_OUT));
        out.put("end", w.end().format(CLOCK_OUT));
        return out;
    }

    /** HH:MM/HH:MM:SS → HH:MM:SS；越界/非法 → 400（上游写面 422 同义）。 */
    private static String normalizeClockOr400(Object raw, String field) {
        String text = String.valueOf(raw == null ? "" : raw).trim();
        String[] parts = text.split(":");
        if (parts.length == 2 || parts.length == 3) {
            try {
                int hh = Integer.parseInt(parts[0]);
                int mm = Integer.parseInt(parts[1]);
                int ss = parts.length == 3 ? Integer.parseInt(parts[2]) : 0;
                if (hh >= 0 && hh < 24 && mm >= 0 && mm < 60 && ss >= 0 && ss < 60) {
                    return String.format("%02d:%02d:%02d", hh, mm, ss);
                }
            } catch (NumberFormatException ignored) {
                // 非数字 → 落到下方 400
            }
        }
        throw new BizException(PreferenceWriteExe.BAD_SHAPE,
                field + " 必须是 HH:MM 或 HH:MM:SS 且合法: " + text);
    }

    /** 非法/缺省回退（读面 fail-safe，上游 _norm_clock 同语义）。 */
    private static LocalTime parseClock(String raw, String fallback) {
        try {
            return LocalTime.parse(raw.trim());
        } catch (RuntimeException e) {
            return LocalTime.parse(fallback.trim());
        }
    }
}
