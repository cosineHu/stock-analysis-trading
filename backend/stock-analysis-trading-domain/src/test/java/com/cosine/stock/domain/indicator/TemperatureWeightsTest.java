package com.cosine.stock.domain.indicator;

import java.util.HashMap;
import java.util.Map;

import org.assertj.core.data.Offset;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

/**
 * 票 M2-05：温度计权重值对象——fail-closed 校验与内部归一（和为 1 的份额）。
 */
class TemperatureWeightsTest {

    @Test
    void balancedDefaultsToQuarterEach() {
        TemperatureWeights w = TemperatureWeights.balanced();
        assertThat(w.trendBreadth()).isEqualTo(25);
        assertThat(w.advanceParticipation()).isEqualTo(25);
        assertThat(w.liquidity()).isEqualTo(25);
        assertThat(w.speculation()).isEqualTo(25);
        assertThat(w.trendBreadthShare() + w.advanceParticipationShare()
                + w.liquidityShare() + w.speculationShare()).isCloseTo(1.0,
                Offset.offset(1e-12));
    }

    @Test
    void sharesAreNormalizedToSumOne() {
        TemperatureWeights w = new TemperatureWeights(50, 25, 12.5, 12.5);
        assertThat(w.trendBreadthShare()).isEqualTo(0.5);
        assertThat(w.advanceParticipationShare()).isEqualTo(0.25);
        assertThat(w.liquidityShare()).isEqualTo(0.125);
        assertThat(w.speculationShare()).isEqualTo(0.125);
    }

    @Test
    void rejectsNegativeWeights() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new TemperatureWeights(-1, 25, 25, 25));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new TemperatureWeights(25, 25, 25, Double.NaN));
    }

    @Test
    void rejectsAllZeroWeights() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new TemperatureWeights(0, 0, 0, 0));
    }

    @Test
    void fromMapParsesFourKeys() {
        Map<String, Object> map = new HashMap<>();
        map.put("trendBreadth", 10);
        map.put("advanceParticipation", 20.5);
        map.put("liquidity", 30);
        map.put("speculation", 40);
        TemperatureWeights w = TemperatureWeights.fromMap(map);
        assertThat(w.trendBreadth()).isEqualTo(10);
        assertThat(w.advanceParticipation()).isEqualTo(20.5);
        assertThat(w.liquidity()).isEqualTo(30);
        assertThat(w.speculation()).isEqualTo(40);
    }

    @Test
    void fromMapIsFailClosedOnMissingOrNonNumeric() {
        Map<String, Object> missing = new HashMap<>();
        missing.put("trendBreadth", 10);
        missing.put("advanceParticipation", 20);
        missing.put("liquidity", 30);
        assertThatIllegalArgumentException().isThrownBy(() -> TemperatureWeights.fromMap(missing));

        Map<String, Object> nonNumeric = new HashMap<>();
        nonNumeric.put("trendBreadth", "abc");
        nonNumeric.put("advanceParticipation", 20);
        nonNumeric.put("liquidity", 30);
        nonNumeric.put("speculation", 40);
        assertThatIllegalArgumentException().isThrownBy(() -> TemperatureWeights.fromMap(nonNumeric));
    }
}
