package com.cosine.stock.domain.notify;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.NotifyErrors;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票17：可路由事件类型解析（NOTIFY-005；TEST 仅供测试端点内部使用，不接受路由配置）。
 */
class EventTypeTest {

    @Test
    void fromAcceptsCodeCaseInsensitively() {
        assertThat(EventType.from("system")).isEqualTo(EventType.SYSTEM);
        assertThat(EventType.from(" Monitor_Hit ")).isEqualTo(EventType.MONITOR_HIT);
        assertThat(EventType.from("BACKTEST_DONE")).isEqualTo(EventType.BACKTEST_DONE);
    }

    @Test
    void fromRejectsUnknownBlankAndNull() {
        assertThatThrownBy(() -> EventType.from("NOPE"))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getErrCode()).isEqualTo(NotifyErrors.EVENT_TYPE_INVALID));
        assertThatThrownBy(() -> EventType.from("")).isInstanceOf(BizException.class);
        assertThatThrownBy(() -> EventType.from(null)).isInstanceOf(BizException.class);
    }

    @Test
    void testIsNotRoutable() {
        assertThatThrownBy(() -> EventType.from("TEST"))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getErrCode()).isEqualTo(NotifyErrors.EVENT_TYPE_INVALID));
    }
}
