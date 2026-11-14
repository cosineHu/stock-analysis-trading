package com.cosine.stock.app.mining;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.MiningErrors;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

/**
 * 挖掘数据面供给（票 M4.5-03 任务④）：launch 前为 sidecar 信封固化
 * {@code data_fingerprint}（协议纪律：顶层字段——票01 worker 读至 EOF 才开跑，
 * 指纹不进 payload）。
 *
 * <ul>
 *   <li><b>data_dir</b>：{@code app.mining.data-dir}，空缺省回退
 *       {@code app.data.dir}（TSP 兼容同源零拷贝——spec「数据面」）；</li>
 *   <li><b>generation</b>：读 {@code DATA_DIR/.matrix_generation_{asset_type}.json}
 *       的 {@code generation} 字段（矩阵构建 marker；票01 直跑测试有写入先例，
 *       worker 的 run_mining_runtime 强校验非空——缺失/损坏 fail-closed
 *       {@link MiningErrors#DATA_UNAVAILABLE}）；</li>
 *   <li><b>latest_enriched_date</b>：enriched 分区枚举最新日期
 *       （{@link ParquetEnrichedRepository#latestPartitionDate()}）；无分区 →
 *       空串（指纹信息性字段，generation 才是强校验面）。</li>
 * </ul>
 *
 * <p>marker 解析为每次 launch 现读（不缓存）——矩阵重建换代后指纹即时跟进，
 * 旧代 run 与新代 run 各自固化其发起时刻的 generation。
 */
@Component
public class MiningDataPlane {

    static final ObjectMapper JSON = new ObjectMapper();

    private final MiningSidecarProperties properties;
    private final DataProperties dataProperties;

    public MiningDataPlane(MiningSidecarProperties properties, DataProperties dataProperties) {
        this.properties = properties;
        this.dataProperties = dataProperties;
    }

    /** sidecar DATA_DIR（app.mining.data-dir 优先，空回退 app.data.dir；绝对化）。 */
    public Path dataDir() {
        String configured = properties.getDataDir();
        String base = configured == null || configured.isBlank()
                ? dataProperties.getDir() : configured;
        return Path.of(base).toAbsolutePath().normalize();
    }

    /**
     * 单条指纹（launch 信封 data_fingerprint 顶层三键；asset_type 决定 marker 文件名，
     * 与 TSP 矩阵布局 {@code .matrix_generation_{asset_type}.json} 对齐）。
     */
    public Fingerprint fingerprint(String assetType) {
        String type = assetType == null || assetType.isBlank() ? "stock" : assetType;
        // 最新交易日按资产面取（checkpoint §三十九：etf 挖掘指纹不再错拿个股面日历）
        return new Fingerprint(type, generation(type), latestEnrichedDate(type));
    }

    /** 矩阵代际（marker 缺失/损坏/generation 空 → fail-closed 400）。 */
    public String generation(String assetType) {
        Path marker = dataDir().resolve(".matrix_generation_" + assetType + ".json");
        if (!Files.isRegularFile(marker)) {
            throw new BizException(MiningErrors.DATA_UNAVAILABLE,
                    "挖掘数据面未就绪：矩阵 generation marker 缺失（" + marker.getFileName()
                            + "），请先构建 enriched 矩阵");
        }
        try {
            JsonNode node = JSON.readTree(Files.readString(marker, StandardCharsets.UTF_8));
            String generation = node.path("generation").asText("");
            if (generation.isBlank()) {
                throw new BizException(MiningErrors.DATA_UNAVAILABLE,
                        "挖掘数据面未就绪：generation marker 缺少 generation 字段");
            }
            return generation;
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            throw new BizException(MiningErrors.DATA_UNAVAILABLE,
                    "挖掘数据面未就绪：generation marker 不可解析（" + e.getMessage() + "）");
        }
    }

    /** enriched 分区枚举最新交易日（缺省个股面；无分区 → 空串，信息性字段不阻塞指纹固化）。 */
    public String latestEnrichedDate() {
        return latestEnrichedDate("stock");
    }

    /** 同上（asset_type 路由求值资产面，checkpoint §三十九）。 */
    public String latestEnrichedDate(String assetType) {
        String subdir = "etf".equals(assetType) ? "kline_etf_enriched" : "kline_daily_enriched";
        LocalDate latest = new ParquetEnrichedRepository(dataDir().toString(), subdir)
                .latestPartitionDate();
        return latest == null ? "" : latest.format(DateTimeFormatter.ISO_LOCAL_DATE);
    }

    /** data_fingerprint（信封顶层固化；键名与票01 worker 协议逐字对齐）。 */
    public record Fingerprint(String assetType, String generation, String latestEnrichedDate) {
    }
}
