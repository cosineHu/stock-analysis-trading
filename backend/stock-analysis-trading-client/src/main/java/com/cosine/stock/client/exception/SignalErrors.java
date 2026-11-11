package com.cosine.stock.client.exception;

import com.alibaba.cola.exception.BizException;

/**
 * 自定义信号域错误码（parity 面，CustomSignalTspController）。
 *
 * <p>存储为用户目录 JSON 文件透传（无域层状态机），错误面小：id 形状校验 400、
 * 读写失败 400（IO 异常包装）、<b>归档/恢复按 id 定位不存在 → 404</b>（上游
 * api/signals.py {@code _set_archived} HTTPException(404) 同语义）。
 */
public final class SignalErrors {

    public static final String ID_INVALID = "SIGNAL-ID-001";
    public static final String NOT_FOUND = "SIGNAL-NOT-FOUND";
    public static final String SAVE_FAILED = "SIGNAL-SAVE-001";

    private SignalErrors() {
    }

    public static BizException idInvalid() {
        return new BizException(ID_INVALID, "非法信号 id");
    }

    /** 归档/恢复目标不存在（上游 404；id 已过形状校验，不回显原始输入）。 */
    public static BizException notFound(String id) {
        return new BizException(NOT_FOUND, "信号不存在: " + id);
    }

    public static BizException saveFailed(String reason) {
        return new BizException(SAVE_FAILED, "信号读写失败: " + reason);
    }
}
