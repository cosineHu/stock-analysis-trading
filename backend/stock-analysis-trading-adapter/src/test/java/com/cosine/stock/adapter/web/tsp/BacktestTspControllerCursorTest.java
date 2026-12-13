package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class BacktestTspControllerCursorTest {

    @Test
    void missingCursorStartsAtZeroAndDecimalCursorIsAccepted() {
        assertThat(BacktestTspController.parseLastEventId(null)).isZero();
        assertThat(BacktestTspController.parseLastEventId("0")).isZero();
        assertThat(BacktestTspController.parseLastEventId("123456")).isEqualTo(123456L);
    }

    @Test
    void negativeSignedWhitespaceAndOverflowCursorsAreRejected() {
        for (String cursor : new String[] {"-1", "+1", " 1", "1 ", "1.0", "9223372036854775808"}) {
            assertThatThrownBy(() -> BacktestTspController.parseLastEventId(cursor))
                    .isInstanceOf(BizException.class);
        }
    }
}
