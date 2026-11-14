package com.cosine.stock.app.market.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.setting.executor.SettingResolveQryExe;
import com.cosine.stock.app.setting.executor.UserSecretProvider;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.indicator.MarketIndicators;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetMarketIndicatorsRepository;
import com.cosine.stock.infrastructure.storage.setting.ConfigDefinitionEntity;
import com.cosine.stock.infrastructure.storage.setting.ConfigDefinitionRepository;
import com.cosine.stock.infrastructure.storage.setting.UserConfigValueRepository;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 票 M2-05：市场指标计算用例（MarketIndicatorsExe）单元测试。
 * enriched 仓储直接供数 → 计算落盘 market_indicators（同日重算幂等）、活跃指数
 * 跨日续算；温度权重经配置链即时解析（用户级覆盖改即生效）；非法权重 fail-closed
 * 且保留上一份好快照；无 enriched 分区日跳过不落盘。
 */
class MarketIndicatorsExeTest {

    static final String WEIGHTS_KEY = MarketIndicatorsExe.WEIGHTS_CONFIG_KEY;
    static final String V9_DEFAULT =
            "{\"trendBreadth\":25,\"advanceParticipation\":25,\"liquidity\":25,\"speculation\":25}";
    static final LocalDate D1 = LocalDate.of(2026, 6, 29);
    static final LocalDate D2 = LocalDate.of(2026, 6, 30);

    @TempDir
    Path dataDir;

    ParquetEnrichedRepository enrichedRepo;
    ParquetMarketIndicatorsRepository marketRepo;
    ConfigDefinitionRepositoryTestDouble definitions;
    UserConfigValuesTestDouble userValues;
    SettingResolveQryExe settings;
    MarketIndicatorsExe exe;

    @BeforeEach
    void setUp() {
        enrichedRepo = new ParquetEnrichedRepository(dataDir.toString());
        marketRepo = new ParquetMarketIndicatorsRepository(dataDir.toString());
        definitions = new ConfigDefinitionRepositoryTestDouble();
        definitions.put(new ConfigDefinitionEntity(WEIGHTS_KEY, "market", "JSON",
                V9_DEFAULT, "USER", "市场温度计四维权重", 11));
        userValues = new UserConfigValuesTestDouble();
        UserSecretProvider noSecrets = (userId, provider) -> Optional.empty();
        settings = new SettingResolveQryExe(definitions, userValues, noSecrets);
        exe = new MarketIndicatorsExe(enrichedRepo, marketRepo, settings);
    }

    static EnrichedRow row(String symbol, LocalDate date, double prevClose, double close,
                           Double amount, int limitUps) {
        KlineRow k = new KlineRow(symbol, date, prevClose,
                Math.max(prevClose, close) * 1.01, Math.min(prevClose, close) * 0.99,
                close, 1000.0, amount);
        return EnrichedRow.builder(k, k).streaks(new LimitStreak(limitUps, 0)).build();
    }

    /** 两标的两日 enriched 分区（D1 平价、D2 +10%/+5%，额 1300/1100）。 */
    void seedTwoDays() {
        enrichedRepo.upsert(List.of(
                row("600519.SH", D1, 10.0, 10.0, 1000.0, 0),
                row("000001.SZ", D1, 10.0, 10.0, 1000.0, 0)));
        enrichedRepo.upsert(List.of(
                row("600519.SH", D2, 10.0, 11.0, 1300.0, 1),
                row("000001.SZ", D2, 10.0, 10.5, 1100.0, 0)));
    }

    @Test
    void computesLatestPartitionAndChainsActiveIndexAcrossDays() {
        seedTwoDays();

        // D1：无回看历史 → changePct 缺 → 指数基点 1000 原样
        Optional<ParquetMarketIndicatorsRepository.DatedIndicators> day1 = exe.compute(D1, 0L);
        assertThat(day1).isPresent();
        assertThat(day1.orElseThrow().indicators().activeMarketIndex()).isEqualTo(1000.0);
        assertThat(day1.orElseThrow().indicators().breadth().total()).isEqualTo(2);

        // D2（管道入口 computeLatest）：前值 = D1 快照 1000 → 续算 × 加权毛收益
        Optional<ParquetMarketIndicatorsRepository.DatedIndicators> day2 = exe.computeLatest(0L);
        assertThat(day2).map(ParquetMarketIndicatorsRepository.DatedIndicators::date).contains(D2);
        assertThat(day2.orElseThrow().indicators().activeMarketIndex())
                .isCloseTo(1000.0 * (1300 * 1.10 + 1100 * 1.05) / 2400.0, within(1e-9));
        assertThat(day2.orElseThrow().indicators().breadth().advancingCount()).isEqualTo(2);
        assertThat(day2.orElseThrow().indicators().temperature().speculationScore()).isEqualTo(5.0);

        // 同日重算幂等：覆盖单行不重复
        exe.computeLatest(0L);
        assertThat(marketRepo.readRange(null, null)).hasSize(2);
    }

    @Test
    void skipsTradeDateWithoutEnrichedPartition() {
        assertThat(exe.compute(D1, 0L)).isEmpty();
        assertThat(exe.computeLatest(0L)).isEmpty();
        assertThat(marketRepo.readLatest(null)).isEmpty();
    }

    @Test
    void userLevelWeightsOverrideAppliesImmediately() {
        // 单标的 20 日平价历史 + 今日 +5%：趋势 0 / 参与 100 / 流动性 50 / 投机 0
        List<EnrichedRow> history = new ArrayList<>();
        for (int i = 20; i >= 1; i--) {
            history.add(row("600519.SH", D2.minusDays(i), 10.0, 10.0, 100.0, 0));
        }
        enrichedRepo.upsert(history);
        enrichedRepo.upsert(List.of(row("600519.SH", D2, 10.0, 10.5, 100.0, 0)));

        double balanced = exe.compute(D2, 7L).orElseThrow()
                .indicators().temperature().score();
        // 趋势 100（+5% 站上 ma20）+ 参与 100 + 流动性 50 + 投机 0 → 均值 62.5
        assertThat(balanced).isCloseTo(62.5, within(1e-9));

        // 用户级覆盖（全押上涨参与度）→ 温度即时变为参与度子分 100
        settings.setUserValue(7L, WEIGHTS_KEY,
                "{\"trendBreadth\":0,\"advanceParticipation\":100,\"liquidity\":0,\"speculation\":0}");
        assertThat(exe.compute(D2, 7L).orElseThrow().indicators().temperature().score())
                .isEqualTo(100.0);

        // 其他用户不受影响（权重是用户级配置，快照按执行用户解析）
        assertThat(exe.compute(D2, 0L).orElseThrow().indicators().temperature().score())
                .isCloseTo(62.5, within(1e-9));
    }

    @Test
    void invalidWeightsFailClosedAndKeepLastGoodSnapshot() {
        seedTwoDays();
        double good = exe.compute(D2, 7L).orElseThrow()
                .indicators().temperature().score();

        settings.setUserValue(7L, WEIGHTS_KEY,
                "{\"trendBreadth\":-1,\"advanceParticipation\":0,\"liquidity\":0,\"speculation\":0}");
        BizException bad = Assertions.catchThrowableOfType(
                () -> exe.compute(D2, 7L), BizException.class);
        assertThat(bad).isNotNull();
        assertThat(bad.getErrCode()).isEqualTo("MKT-001");

        // fail-closed：坏权重不落盘，上一份好快照保留
        MarketIndicators kept = marketRepo.readLatest(null).orElseThrow().indicators();
        assertThat(kept.temperature().score()).isEqualTo(good);
    }

    @Test
    void unregisteredWeightsConfigPropagatesConfigError() {
        MarketIndicatorsExe orphan = new MarketIndicatorsExe(enrichedRepo, marketRepo,
                new SettingResolveQryExe(new ConfigDefinitionRepositoryTestDouble(),
                        userValues, (u, p) -> Optional.empty()));
        enrichedRepo.upsert(List.of(row("600519.SH", D1, 10.0, 11.0, 100.0, 0)));
        BizException unregistered = Assertions.catchThrowableOfType(
                () -> orphan.compute(D1, 0L), BizException.class);
        assertThat(unregistered).isNotNull();
        assertThat(unregistered.getErrCode()).isEqualTo("CFG-001");
    }

    /** CrudRepository 全抽象方法的内存实现（注册表双打）。 */
    static final class ConfigDefinitionRepositoryTestDouble
            implements ConfigDefinitionRepository {

        private final Map<String, ConfigDefinitionEntity> store = new HashMap<>();

        void put(ConfigDefinitionEntity entity) {
            store.put(entity.getConfigKey(), entity);
        }

        @Override
        public Optional<ConfigDefinitionEntity> findById(String key) {
            return Optional.ofNullable(store.get(key));
        }

        @Override
        public List<ConfigDefinitionEntity> findByCategoryOrderBySort(String category) {
            return store.values().stream()
                    .filter(e -> category.equals(e.getCategory()))
                    .sorted(Comparator.comparing(ConfigDefinitionEntity::getSort))
                    .toList();
        }

        @Override
        public <S extends ConfigDefinitionEntity> S save(S entity) {
            store.put(entity.getConfigKey(), entity);
            return entity;
        }

        @Override
        public <S extends ConfigDefinitionEntity> List<S> saveAll(Iterable<S> entities) {
            List<S> out = new ArrayList<>();
            entities.forEach(e -> out.add(save(e)));
            return out;
        }

        @Override
        public boolean existsById(String key) {
            return store.containsKey(key);
        }

        @Override
        public List<ConfigDefinitionEntity> findAll() {
            return List.copyOf(store.values());
        }

        @Override
        public List<ConfigDefinitionEntity> findAllById(Iterable<String> ids) {
            List<ConfigDefinitionEntity> out = new ArrayList<>();
            for (String id : ids) {
                Optional.ofNullable(store.get(id)).ifPresent(out::add);
            }
            return out;
        }

        @Override
        public long count() {
            return store.size();
        }

        @Override
        public void deleteById(String key) {
            store.remove(key);
        }

        @Override
        public void delete(ConfigDefinitionEntity entity) {
            store.remove(entity.getConfigKey());
        }

        @Override
        public void deleteAllById(Iterable<? extends String> keys) {
            keys.forEach(store::remove);
        }

        @Override
        public void deleteAll(Iterable<? extends ConfigDefinitionEntity> entities) {
            entities.forEach(e -> delete(e));
        }

        @Override
        public void deleteAll() {
            store.clear();
        }
    }

    /** 绕开 JdbcTemplate 的 user_config_values 内存实现（仅重写三方法）。 */
    static final class UserConfigValuesTestDouble extends UserConfigValueRepository {

        private final Map<Long, Map<String, String>> values = new HashMap<>();

        UserConfigValuesTestDouble() {
            super(null);
        }

        @Override
        public Optional<String> findValue(long userId, String configKey) {
            return Optional.ofNullable(values.get(userId)).map(m -> m.get(configKey));
        }

        @Override
        public void upsert(long userId, String configKey, String rawValue) {
            values.computeIfAbsent(userId, k -> new HashMap<>()).put(configKey, rawValue);
        }

        @Override
        public void delete(long userId, String configKey) {
            Map<String, String> m = values.get(userId);
            if (m != null) {
                m.remove(configKey);
            }
        }
    }
}
