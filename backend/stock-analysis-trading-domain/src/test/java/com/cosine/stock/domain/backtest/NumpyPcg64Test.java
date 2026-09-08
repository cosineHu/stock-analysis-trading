package com.cosine.stock.domain.backtest;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * numpy PCG64 复刻的参考序列锁定（参考值由 numpy 1.24.3 探针实测生成，
 * 见类 javadoc；蒙卡 golden 对拍依赖此随机流与 Python 逐位一致）。
 */
class NumpyPcg64Test {

    @Test
    void seedSequenceMatchesNumpyGenerateState4U64() {
        assertThat(toUnsigned(NumpyPcg64.seedSequenceGenerateState(42L, 4)))
                .containsExactly("11465652750463011511", "15382171918060459190",
                        "9018504550953525431", "3703499796004394495");
        assertThat(toUnsigned(NumpyPcg64.seedSequenceGenerateState(7L, 4)))
                .containsExactly("16920295385781661272", "610735763742393210",
                        "7078124019849193311", "12917519645081627820");
        assertThat(toUnsigned(NumpyPcg64.seedSequenceGenerateState(123456789L, 4)))
                .containsExactly("5976902797103608158", "11230215241436205182",
                        "1766494744865860250", "7661475472903581292");
    }

    @Test
    void integersSmallBoundUsesBuffered32BitPath() {
        assertThat(NumpyPcg64.fromSeed(42L).integers(0, 60, 24))
                .containsExactly(5L, 46L, 39L, 26L, 25L, 51L, 5L, 41L, 12L, 5L, 31L, 58L,
                        44L, 45L, 43L, 47L, 30L, 7L, 50L, 27L, 30L, 22L, 10L, 55L);
        assertThat(NumpyPcg64.fromSeed(42L).integers(0, 2000, 16))
                .containsExactly(178L, 1547L, 1309L, 877L, 866L, 1717L, 171L, 1394L,
                        402L, 188L, 1052L, 1951L, 1471L, 1522L, 1434L, 1572L);
        assertThat(NumpyPcg64.fromSeed(7L).integers(1, 60, 12))
                .containsExactly(56L, 37L, 41L, 53L, 35L, 46L, 50L, 14L, 4L, 18L, 17L, 52L);
        assertThat(NumpyPcg64.fromSeed(42L).integers(0, 65, 12))
                .containsExactly(5L, 50L, 42L, 28L, 28L, 55L, 5L, 45L, 13L, 6L, 34L, 63L);
    }

    @Test
    void integersLargeBoundUsesLemire64() {
        assertThat(NumpyPcg64.fromSeed(42L).integers(0, 1L << 40, 8))
                .containsExactly(850973674774L, 482551947687L, 944038396526L, 766764256790L,
                        103549089075L, 1072708119942L, 836881952700L, 864286843831L);
    }

    @Test
    void sameSeedReproducesSameStream() {
        assertThat(NumpyPcg64.fromSeed(42L).integers(0, 1000, 64))
                .containsExactly(NumpyPcg64.fromSeed(42L).integers(0, 1000, 64));
    }

    private static String[] toUnsigned(long[] words) {
        String[] out = new String[words.length];
        for (int i = 0; i < words.length; i++) {
            out[i] = Long.toUnsignedString(words[i]);
        }
        return out;
    }
}
