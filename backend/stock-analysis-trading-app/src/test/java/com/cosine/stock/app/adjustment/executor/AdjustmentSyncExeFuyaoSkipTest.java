package com.cosine.stock.app.adjustment.executor;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.cosine.stock.app.data.executor.SystemDataSourceKeys;
import com.cosine.stock.app.setting.executor.SettingResolveQryExe;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoException;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowClient;
import com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 复权因子逐符号容错（补记·五十六）：上游对单个标的回 caller error（典型
 * code=1002 Unknown thscode——本地目录含已退市/改名/待摘牌标的）时必须
 * **跳过该符号**继续其余标的，而不是整批失败。
 *
 * <p>实证事故：601198.SH 连续两日（2026-11-16、11-17）让 post-market 管道
 * 在 adjustment-sync 步骤整批失败，当日全市场行情拉不下来。复权因子是
 * 逐标的拉取，任一脏代码不该阻断数千只正常标的。
 *
 * <p>反向保障：非 caller error（重试耗尽/凭证故障）仍须上抛 fail-fast——
 * 否则真实的服务/配置故障会被静默吞成「跳过」。
 *
 * <p>桩法：模块无 Mockito 依赖（惯例），全部用匿名子类；只覆盖被测路径真正
 * 触达的协作点（阈值解析 / 双源拉取 / 落盘 / 差异记录）。
 */
class AdjustmentSyncExeFuyaoSkipTest {

    /** 探针：记录被请求的符号序列，脚本化「上游不认识」的符号。 */
    private static final class ProbeFuyaoClient extends FuyaoClient {
        final List<String> requested = new ArrayList<>();
        final String unknownSymbol;
        final boolean retryExhausted;

        ProbeFuyaoClient(String unknownSymbol, boolean retryExhausted) {
            super(null, null);
            this.unknownSymbol = unknownSymbol;
            this.retryExhausted = retryExhausted;
        }

        @Override
        public Optional<com.fasterxml.jackson.databind.JsonNode> adjustmentFactors(
                String apiKey, String thscode, String from, String to) {
            requested.add(thscode);
            if (thscode.equals(unknownSymbol)) {
                if (retryExhausted) {
                    throw FuyaoException.retryExhausted(500, "upstream unavailable", "req-x", 3);
                }
                // 上游 200 信封里的 caller error（真实形状：code=1002 Unknown thscode）
                throw FuyaoException.callerError(1002, "Unknown thscode: " + thscode, "req-test");
            }
            return Optional.empty();   // 无除权事件——不影响容错断言
        }
    }

    /** 阈值配置桩：返回合法值（"0"）避免走真实配置链。 */
    private static final class StubSettings extends SettingResolveQryExe {
        StubSettings() {
            super(null, null, null);
        }

        @Override
        public Resolved resolve(long userId, String configKey) {
            return new Resolved("0", "stub");
        }
    }

    private static AdjustmentSyncExe exeWith(FuyaoClient fuyao) {
        SystemDataSourceKeys envKeys = provider -> Optional.of("test-key");
        TickFlowClient tickflow = new TickFlowClient(null, null, "none", null) {
            @Override
            public com.fasterxml.jackson.databind.JsonNode adjFactorsBatch(
                    String apiKey, List<String> symbols, Long startMs, Long endMs) {
                // 空因子集合（合法 JSON 形状），让 TickFlow 侧走通不抛
                return com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
            }
        };
        ParquetKlineRepository kline = new ParquetKlineRepository(".") {
            @Override
            public List<com.cosine.stock.domain.market.KlineRow> readDaily(String thscode, int days) {
                return List.of();
            }
        };
        ParquetAdjFactorRepository adjRepo = new ParquetAdjFactorRepository(".") {
            @Override
            public int upsert(List<com.cosine.stock.domain.market.adjustment.AdjustmentFactor> factors) {
                return factors.size();
            }
        };
        // auditLogs 传 null 是安全的：本测试的因子事件全为空 → merge 无 exceed，
        // auditLogs.save 根本不会被触达（差异落盘不在本测试关注面）。
        return new AdjustmentSyncExe(fuyao, tickflow, kline, adjRepo,
                new StubSettings(), null, null, null,
                new AdjustmentDiscrepancyStore(), envKeys);
    }

    @Test
    void unknownThscodeIsSkippedAndRestProceeds() {
        ProbeFuyaoClient probe = new ProbeFuyaoClient("601198.SH", false);

        assertThatCode(() -> exeWith(probe).syncForPipeline(
                List.of("600000.SH", "601198.SH", "000001.SZ")))
                .as("单符号 caller error 不应让整批失败")
                .doesNotThrowAnyException();

        // InstrumentTable 归一后是 Set 语义（顺序不保证），故只断言集合与规模：
        // 三个符号都被请求 = 单个失败没有提前中断整批
        assertThat(probe.requested)
                .as("跳过的符号之后的标的仍须被请求（不是提前中断）")
                .containsExactlyInAnyOrder("600000.SH", "601198.SH", "000001.SZ");
    }

    @Test
    void retryExhaustedStillFailsFast() {
        ProbeFuyaoClient probe = new ProbeFuyaoClient("600000.SH", true);

        assertThatThrownBy(() -> exeWith(probe).syncForPipeline(List.of("600000.SH")))
                .as("非数据类错误仍须上抛，不能被静默吞成「跳过」")
                .isInstanceOf(FuyaoException.class);
    }
}
