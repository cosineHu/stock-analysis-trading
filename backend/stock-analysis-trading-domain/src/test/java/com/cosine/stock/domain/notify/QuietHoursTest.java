package com.cosine.stock.domain.notify;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.NotifyErrors;
import org.junit.jupiter.api.Test;

import java.time.LocalTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票17 AC5：免打扰时段 —— 半开窗口 [start, end) 边界精确判定 + 跨午夜环形窗口 +
 * 全天窗口（start==end）+ 解析 fail-closed。
 */
class QuietHoursTest {

    @Test
    void normalWindowBoundariesHalfOpen() {
        QuietHours quiet = new QuietHours(LocalTime.of(12, 0), LocalTime.of(14, 0));
        assertThat(quiet.contains(LocalTime.of(12, 0))).isTrue();    // 起点：quiet
        assertThat(quiet.contains(LocalTime.of(13, 59))).isTrue();
        assertThat(quiet.contains(LocalTime.of(14, 0))).isFalse();   // 终点：恢复
        assertThat(quiet.contains(LocalTime.of(11, 59))).isFalse();
        assertThat(quiet.contains(LocalTime.of(0, 0))).isFalse();
    }

    @Test
    void overnightWindowCoversMidnight() {
        QuietHours quiet = new QuietHours(LocalTime.of(22, 0), LocalTime.of(7, 0));
        assertThat(quiet.contains(LocalTime.of(22, 0))).isTrue();    // 起点
        assertThat(quiet.contains(LocalTime.of(23, 30))).isTrue();
        assertThat(quiet.contains(LocalTime.of(0, 0))).isTrue();     // 跨午夜
        assertThat(quiet.contains(LocalTime.of(6, 59))).isTrue();
        assertThat(quiet.contains(LocalTime.of(7, 0))).isFalse();    // 终点
        assertThat(quiet.contains(LocalTime.of(12, 0))).isFalse();
        assertThat(quiet.contains(LocalTime.of(21, 59))).isFalse();
    }

    @Test
    void equalStartEndMeansAllDay() {
        QuietHours quiet = new QuietHours(LocalTime.of(9, 30), LocalTime.of(9, 30));
        assertThat(quiet.contains(LocalTime.MIN)).isTrue();
        assertThat(quiet.contains(LocalTime.of(9, 30))).isTrue();
        assertThat(quiet.contains(LocalTime.MAX)).isTrue();
    }

    @Test
    void parseAcceptsHHmm() {
        assertThat(QuietHours.parse("22:00", "07:00"))
                .isEqualTo(new QuietHours(LocalTime.of(22, 0), LocalTime.of(7, 0)));
    }

    @Test
    void parseFailsClosedOnBadInput() {
        assertThatThrownBy(() -> QuietHours.parse("22:00", null))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getErrCode()).isEqualTo(NotifyErrors.ROUTE_INVALID));
        assertThatThrownBy(() -> QuietHours.parse(null, "07:00")).isInstanceOf(BizException.class);
        assertThatThrownBy(() -> QuietHours.parse("25:99", "07:00"))
                .hasMessageContaining("quiet_start");
        assertThatThrownBy(() -> QuietHours.parse("ab:cd", "07:00"))
                .hasMessageContaining("quiet_start");
    }
}
