package com.cosine.stock.app.mining;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.convert.DurationUnit;

import java.time.Duration;
import java.time.temporal.ChronoUnit;

/**
 * 受管 mining sidecar 配置（票 M4.5-03；ADR-0007「Java 门房」，键面在票01 已
 * 占位于 application.yaml {@code app.mining.*}）。
 *
 * <ul>
 *   <li>{@code python}：sidecar 解释器（PATH 解析；可用 app.mining.python 覆盖）；</li>
 *   <li>{@code data-dir}：sidecar DATA_DIR；空 = 沿用 app.data.dir（TSP 兼容
 *       同源零拷贝——spec「数据面」）；</li>
 *   <li>{@code run-timeout-minutes}：门房超时上限，到期 destroy 进程归 failed 终态
 *       （worker 协作取消不依赖此值）。绑定 Duration + 分钟单位：yaml 写裸数字
 *       = 分钟（沿用既有键形态），测试可写 {@code 800ms} 之类短窗；</li>
 *   <li>{@code worker-script}：worker 脚本路径覆盖——仅测试注入桩 worker 用；
 *       空 = 从 cwd 逐级向上解析仓库内 {@code scripts/sidecar/mining_worker.py}
 *       （与票01 边界测试同源解析，测试与生产同一条脚本）。</li>
 * </ul>
 */
@ConfigurationProperties(prefix = "app.mining")
public class MiningSidecarProperties {

    /** sidecar 解释器（PATH 解析）。 */
    private String python = "python";

    /** sidecar DATA_DIR；空 = 沿用 app.data.dir。 */
    private String dataDir = "";

    /** 门房超时上限（裸数字 = 分钟；到期 destroy → failed 终态）。 */
    @DurationUnit(ChronoUnit.MINUTES)
    private Duration runTimeoutMinutes = Duration.ofMinutes(30);

    /** worker 脚本路径覆盖（测试注入桩 worker；空 = 仓库脚本走 cwd 逐级解析）。 */
    private String workerScript = "";

    public String getPython() {
        return python;
    }

    public void setPython(String python) {
        this.python = python;
    }

    public String getDataDir() {
        return dataDir;
    }

    public void setDataDir(String dataDir) {
        this.dataDir = dataDir;
    }

    public Duration getRunTimeoutMinutes() {
        return runTimeoutMinutes;
    }

    public void setRunTimeoutMinutes(Duration runTimeoutMinutes) {
        this.runTimeoutMinutes = runTimeoutMinutes;
    }

    public String getWorkerScript() {
        return workerScript;
    }

    public void setWorkerScript(String workerScript) {
        this.workerScript = workerScript;
    }
}
