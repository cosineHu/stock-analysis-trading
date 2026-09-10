package com.cosine.stock.app.mining;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Python 子进程安全策略单点（架构评审候选 7；加固 ADR-0007 安全硬约束——
 * 「子进程环境变量不含任何密钥」从纪律上升为结构）。全部受管 Python 子进程
 * （mining sidecar / py_compile 校验）经 {@link #whitelistedEnvironment()}
 * 取环境，键集唯一演化点；跨进程类型的一致性由测试断言。
 */
public final class PythonProcessPolicy {

    /**
     * 环境白名单（票01 边界测试同款清单；审查 S2 红线：宿主其余变量含密钥类
     * 一律不进子进程）。LC_CTYPE 为 JDK Linux ProcessBuilder 注入面（CI run#60
     * 实证），明示收录。
     */
    public static final String[] ENV_WHITELIST = {
            "PATH", "PYTHONUNBUFFERED", "SYSTEMROOT", "SYSTEMDRIVE", "COMSPEC",
            "TEMP", "TMP", "APPDATA", "PYTHONPATH",
            "PROCESSOR_IDENTIFIER", "PROCESSOR_ARCHITECTURE",
            "NUMBER_OF_PROCESSORS", "OS", "LC_CTYPE",
    };

    private PythonProcessPolicy() {
    }

    /** 白名单环境拷贝（宿主变量按名单透传，PYTHONUNBUFFERED 强制 1 供 JSONL 逐行 flush）。 */
    public static Map<String, String> whitelistedEnvironment() {
        Map<String, String> env = new LinkedHashMap<>();
        for (String key : ENV_WHITELIST) {
            String value = System.getenv(key);
            if (value != null) {
                env.put(key, value);
            }
        }
        env.put("PYTHONUNBUFFERED", "1");
        return env;
    }
}
