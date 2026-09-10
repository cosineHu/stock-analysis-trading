package com.cosine.stock.client.exception;

import com.cosine.stock.client.util.SafeEcho;
import com.alibaba.cola.exception.BizException;

/**
 * 数据源凭证/能力探测域错误码（票18；与 AuthErrors/LlmErrors/NotifyErrors 同风格）。
 */
public final class DataSourceErrors {

    public static final String PROVIDER_INVALID = "DS-001";
    public static final String SCHEMA_INVALID = "DS-002";
    public static final String SOURCE_NOT_FOUND = "DS-003";
    public static final String NAME_TAKEN = "DS-004";
    public static final String KEY_REQUIRED = "DS-005";
    public static final String ALREADY_DONATED = "DS-006";

    private DataSourceErrors() {
    }

    public static BizException providerInvalid(String raw) {
        return new BizException(PROVIDER_INVALID, "不支持的数据源类型: " + safe(raw)
                + "（可用 tickflow/fuyao）");
    }

    /** schema fail-closed（名称/档位/路由字段非法均拒，AC1）。 */
    public static BizException schemaInvalid(String field, String reason) {
        return new BizException(SCHEMA_INVALID, "数据源配置不合法 [" + field + "]: " + reason);
    }

    public static BizException sourceNotFound(long dataSourceId) {
        return new BizException(SOURCE_NOT_FOUND, "数据源配置不存在: " + dataSourceId);
    }

    public static BizException nameTaken(String name) {
        return new BizException(NAME_TAKEN, "数据源名称已存在: " + safe(name));
    }

    /** 操作要求已有凭证（捐赠/探测付费档）但该数据源未存 key。 */
    public static BizException keyRequired(long dataSourceId) {
        return new BizException(KEY_REQUIRED, "数据源尚未配置 API Key: " + dataSourceId);
    }

    public static BizException alreadyDonated(long dataSourceId) {
        return new BizException(ALREADY_DONATED, "数据源已捐入全局池: " + dataSourceId);
    }

    /** 错误回显净化（票03 口径；架构评审候选 1 归一——单点 SafeEcho.sanitize）。 */
    private static String safe(String raw) {
        return SafeEcho.sanitize(raw);
    }
}
