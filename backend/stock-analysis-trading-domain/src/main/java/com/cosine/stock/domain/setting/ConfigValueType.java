package com.cosine.stock.domain.setting;

import com.alibaba.cola.exception.BizException;

/**
 * 配置值类型（fail-closed 校验：不合法即拒，不静默修正）。
 */
public enum ConfigValueType {

    STRING {
        @Override
        public String validate(String raw) {
            return raw;
        }
    },
    INT {
        @Override
        public String validate(String raw) {
            try {
                return String.valueOf(Long.parseLong(raw.trim()));
            } catch (NumberFormatException e) {
                throw invalid("INT", raw);
            }
        }
    },
    BOOL {
        @Override
        public String validate(String raw) {
            String normalized = raw.trim().toLowerCase();
            if (!"true".equals(normalized) && !"false".equals(normalized)) {
                throw invalid("BOOL", raw);
            }
            return normalized;
        }
    },
    JSON {
        @Override
        public String validate(String raw) {
            if (!raw.trim().startsWith("{") && !raw.trim().startsWith("[")) {
                throw invalid("JSON", raw);
            }
            return raw;   // 深层 schema 校验由注册表 validation_rule 扩展，MVP 校验形状
        }
    };

    public abstract String validate(String raw);

    static BizException invalid(String type, String raw) {
        return new BizException("CFG-002", "配置值类型不合法：期望 " + type + "，实际 \"" + raw + "\"");
    }
}
