package com.cosine.stock.adapter.web.workbench;

import com.alibaba.cola.exception.BizException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResearchTspControllerCursorTest {

    @Test
    void cursorAtBufferSizeIsAcceptedIncludingTerminalCursor() {
        assertThatCode(() -> ResearchTspController.validateCursor(5, 5))
                .doesNotThrowAnyException();
    }

    @Test
    void cursorBeyondBufferSizeIsRejected() {
        assertThatThrownBy(() -> ResearchTspController.validateCursor(6, 5))
                .isInstanceOf(BizException.class);
    }

    @Test
    void negativeCursorIsRejected() {
        assertThatThrownBy(() -> ResearchTspController.validateCursor(-1, 5))
                .isInstanceOf(BizException.class);
    }

    @Test
    void cursorWithinBufferIsAccepted() {
        assertThatCode(() -> ResearchTspController.validateCursor(3, 5))
                .doesNotThrowAnyException();
    }
}
