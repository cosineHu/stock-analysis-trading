package com.cosine.stock.domain.backtest;

import java.util.ArrayList;
import java.util.List;

/**
 * numpy {@code np.random.default_rng}（PCG64 位发生器）的 Java 复刻。
 *
 * <p>仅服务蒙卡回撤（{@code BacktestEngine#mcDrawdownPercentiles}）的自助重抽样：
 * golden 对拍要求同种子（固定 42）产生与 TSP Python 完全相同的重抽样索引，
 * 因此这里逐位复刻 numpy v1.24 的随机流，算法依据 numpy 源码：
 * <ul>
 *   <li>{@code bit_generator.pyx}——SeedSequence（hashmix/mix/generate_state，
 *       Melissa O'Neill seed_seq 变体，熵 uint32 低位在前）；</li>
 *   <li>{@code pcg64.h}——setseq_128 LCG 步进（128 位乘法常数
 *       0x2360ED051FC65DA44385DF649FCCF645）+ XSL-RR 输出
 *       （rotr(high ^ low, high &gt;&gt; 58)）；next32 高 32 位缓冲（低 32 位先出）；</li>
 *   <li>{@code distributions.h}——Lemire 有界整数（128 位乘积取高位 +
 *       threshold 拒绝）；{@code Generator.integers} 以「上界 − 下界」为<b>排他</b>界：
 *       界 ≤ 2^32−1 走 32 位缓冲路径（next32），否则走 64 位路径（next64）。</li>
 * </ul>
 *
 * <p>已用 numpy 1.24.3 探针逐位验证（SeedSequence 4×uint64 状态字、
 * 小/中/大界与带偏移的 integers 序列）；单元测试锁定参考序列防漂移。
 * 线程不安全（单次蒙卡内串行使用）。
 */
public final class NumpyPcg64 {

    /** SeedSequence hashmix/generate_state 常数（bit_generator.pyx）。 */
    private static final int INIT_A = 0x43b0d7e5;
    private static final int MULT_A = 0x931e8875;
    private static final int INIT_B = 0x8b51f9dd;
    private static final int MULT_B = 0x58f38ded;
    private static final int MIX_MULT_L = 0xca01f9dd;
    private static final int MIX_MULT_R = 0x4973f715;
    private static final int XSHIFT = 16;
    /** PCG 默认 128 位 LCG 乘法常数的高/低 64 位（pcg64.h PCG_DEFAULT_MULTIPLIER_128）。 */
    private static final long MULT_HIGH = 0x2360ED051FC65DA4L;
    private static final long MULT_LOW = 0x4385DF649FCCF645L;

    private long stateHigh;
    private long stateLow;
    private long incHigh;
    private long incLow;
    private boolean hasUint32;
    private int uintegerBuffer;

    private NumpyPcg64(long[] seedWords) {
        // pcg64_set_seed: state128 = (w0<<64)|w1，initseq128 = (w2<<64)|w3
        // pcg_setseq_128_srandom_r: state=0; inc=(initseq<<1)|1; step(); state+=initstate; step();
        stateHigh = 0L;
        stateLow = 0L;
        incHigh = (seedWords[2] << 1) | (seedWords[3] >>> 63);
        incLow = (seedWords[3] << 1) | 1L;
        step();
        long[] summed = add128(stateHigh, stateLow, seedWords[0], seedWords[1]);
        stateHigh = summed[0];
        stateLow = summed[1];
        step();
    }

    /** 等价 numpy {@code default_rng(seed)}：SeedSequence(seed) 派生 128 位 state/inc 后初始化。 */
    public static NumpyPcg64 fromSeed(long seed) {
        return new NumpyPcg64(seedSequenceGenerateState(seed, 4));
    }

    /** SeedSequence(seed).generate_state(nWords, np.uint64)（spawn_key 不支持——蒙卡只用整数种子）。 */
    static long[] seedSequenceGenerateState(long seed, int nWords) {
        int[] pool = mixEntropy(coerceToUint32Words(seed));
        int hashConst = INIT_B;
        int[] words32 = new int[2 * nWords];
        for (int i = 0; i < words32.length; i++) {
            int dataVal = pool[i % pool.length];
            dataVal ^= hashConst;
            hashConst *= MULT_B;
            dataVal *= hashConst;
            dataVal ^= dataVal >>> XSHIFT;
            words32[i] = dataVal;
        }
        long[] out = new long[nWords];
        for (int i = 0; i < nWords; i++) {
            // '<u4'.view('<u8')：uint32 对按小端合并为 uint64
            out[i] = (words32[2 * i] & 0xFFFFFFFFL) | ((words32[2 * i + 1] & 0xFFFFFFFFL) << 32);
        }
        return out;
    }

    /** bit_generator.pyx SeedSequence.mix_entropy（pool_size=4）。 */
    private static int[] mixEntropy(int[] entropy) {
        int[] pool = new int[4];
        int[] hashConst = {INIT_A};
        for (int i = 0; i < 4; i++) {
            pool[i] = hashmix(i < entropy.length ? entropy[i] : 0, hashConst);
        }
        for (int iSrc = 0; iSrc < 4; iSrc++) {
            for (int iDst = 0; iDst < 4; iDst++) {
                if (iSrc != iDst) {
                    pool[iDst] = mix(pool[iDst], hashmix(pool[iSrc], hashConst));
                }
            }
        }
        for (int iSrc = 4; iSrc < entropy.length; iSrc++) {
            for (int iDst = 0; iDst < 4; iDst++) {
                pool[iDst] = mix(pool[iDst], hashmix(entropy[iSrc], hashConst));
            }
        }
        return pool;
    }

    private static int hashmix(int value, int[] hashConst) {
        value ^= hashConst[0];
        hashConst[0] *= MULT_A;
        value *= hashConst[0];
        value ^= value >>> XSHIFT;
        return value;
    }

    private static int mix(int x, int y) {
        int result = MIX_MULT_L * x - MIX_MULT_R * y;
        result ^= result >>> XSHIFT;
        return result;
    }

    /** Generator.integers(low, highExclusive) 的 count 个取样（C 序行主填充）。 */
    public long[] integers(long low, long highExclusive, int count) {
        long bound = highExclusive - low;
        if (bound <= 0) {
            throw new IllegalArgumentException("bound must be positive: " + bound);
        }
        long[] out = new long[count];
        if (bound <= 0xFFFF_FFFFL) {
            for (int i = 0; i < count; i++) {
                out[i] = low + bufferedBoundedLemire32((int) bound);
            }
        } else {
            for (int i = 0; i < count; i++) {
                out[i] = low + lemire64(bound);
            }
        }
        return out;
    }

    public long next64() {
        step();
        long x = stateHigh ^ stateLow;
        int rot = (int) (stateHigh >>> 58);
        return Long.rotateRight(x, rot);
    }

    /** next32：一次 64 位抽取低 32 位先出，高 32 位缓冲到下次（pcg64.h pcg64_next32）。 */
    public int next32() {
        if (hasUint32) {
            hasUint32 = false;
            return uintegerBuffer;
        }
        long next = next64();
        uintegerBuffer = (int) (next >>> 32);
        hasUint32 = true;
        return (int) (next & 0xFFFFFFFFL);
    }

    /** state = state × MULT + inc（mod 2^128），位级拆解乘法。 */
    private void step() {
        long low = stateLow * MULT_LOW;
        long crossHigh = Math.unsignedMultiplyHigh(stateLow, MULT_LOW)
                + stateHigh * MULT_LOW
                + stateLow * MULT_HIGH;
        // state×MULT = 128 位 (crossHigh : low)，再与 inc 做 128 位加法
        long[] summed = add128(crossHigh, low, incHigh, incLow);
        stateHigh = summed[0];
        stateLow = summed[1];
    }

    private long lemire64(long bound) {
        long threshold = Long.remainderUnsigned(-bound, bound);
        long rand = next64();
        long low = rand * bound;
        if (Long.compareUnsigned(low, bound) < 0) {
            while (Long.compareUnsigned(low, threshold) < 0) {
                rand = next64();
                low = rand * bound;
            }
        }
        return Math.unsignedMultiplyHigh(rand, bound);
    }

    private int bufferedBoundedLemire32(int bound) {
        int threshold = Integer.remainderUnsigned(-bound, bound);
        int rand = next32();
        long product = (rand & 0xFFFFFFFFL) * (bound & 0xFFFFFFFFL);
        int low = (int) product;
        if (Integer.compareUnsigned(low, bound) < 0) {
            while (Integer.compareUnsigned(low, threshold) < 0) {
                rand = next32();
                product = (rand & 0xFFFFFFFFL) * (bound & 0xFFFFFFFFL);
                low = (int) product;
            }
        }
        return (int) (product >>> 32);
    }

    private static long[] add128(long ah, long al, long bh, long bl) {
        long lo = al + bl;
        long carry = Long.compareUnsigned(lo, al) < 0 ? 1L : 0L;
        return new long[] {ah + bh + carry, lo};
    }

    private static int[] coerceToUint32Words(long seed) {
        // _coerce_to_uint32_array：非负整数 → 低位在前；0 → [0]
        long value = seed;
        List<Integer> words = new ArrayList<>();
        if (value == 0) {
            words.add(0);
        }
        while (value > 0) {
            words.add((int) (value & 0xFFFFFFFFL));
            value >>>= 32;
        }
        int[] out = new int[words.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = words.get(i);
        }
        return out;
    }
}
