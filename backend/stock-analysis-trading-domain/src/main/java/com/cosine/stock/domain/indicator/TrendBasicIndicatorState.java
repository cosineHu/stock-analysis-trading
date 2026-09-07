package com.cosine.stock.domain.indicator;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedList;

/**
 * 趋势/基础族指标的增量推进状态（票 M2-02，单 symbol）。
 *
 * <p>状态 = 有界窗口缓冲（近 60 个复权 close、近 5 个 volume）+ 前收——
 * 足以支撑 {@code append(newRow)} 闭式推进 MA/量比/涨跌幅全部列。
 * 窗口均值直接由缓冲逐元素求和得出（非滚动部分和）：增量 append 与全量
 * compute 共享同一算术，两条路径<b>逐位相等</b>（不变量测试锁定），
 * 求和顺序漂移在 60 元素窗口下不构成精度问题。
 *
 * <p>volume 允许 null（未披露）入缓冲——polars rolling 语义下 null 污染整窗，
 * 均值在含 null 元素时为 null。
 */
public final class TrendBasicIndicatorState {

    /** 最大均线窗口（ma60）。 */
    static final int MAX_MA_WINDOW = 60;
    static final int VOL_WINDOW = 5;

    private final Deque<Double> closeWindow = new ArrayDeque<>(MAX_MA_WINDOW);
    /** 近 5 个 volume（含当日，append 后）；LinkedList 容纳 null=未披露（ArrayDeque 拒绝 null）。 */
    private final Deque<Double> volumeWindow = new LinkedList<>();
    private Double prevClose;

    TrendBasicIndicatorState() {
    }

    /** 追加一行复权行情并推进窗口（package-private：经 calculator.append 调用）。 */
    void push(double close, Double volume) {
        closeWindow.addLast(close);
        if (closeWindow.size() > MAX_MA_WINDOW) {
            closeWindow.removeFirst();
        }
        volumeWindow.addLast(volume);
        if (volumeWindow.size() > VOL_WINDOW) {
            volumeWindow.removeFirst();
        }
        prevClose = close;
    }

    /** 前 close（首行前为 null）。 */
    Double prevClose() {
        return prevClose;
    }

    /** 最近 N 个 close 的均值；不足 N → null（close 恒非 null，无需污染语义）。 */
    Double meanClose(int window) {
        if (closeWindow.size() < window) {
            return null;
        }
        double sum = 0;
        int n = 0;
        Iterator<Double> it = closeWindow.descendingIterator();
        while (it.hasNext() && n < window) {
            sum += it.next();
            n++;
        }
        return sum / n;
    }

    /** 最近 N 个 volume 的均值；不足 N 或窗口含 null（未披露）→ null。 */
    Double meanVolume(int window) {
        if (volumeWindow.size() < window) {
            return null;
        }
        double sum = 0;
        int n = 0;
        boolean hasNull = false;
        Iterator<Double> it = volumeWindow.descendingIterator();
        while (it.hasNext() && n < window) {
            Double v = it.next();
            if (v == null) {
                hasNull = true;
            } else {
                sum += v;
            }
            n++;
        }
        return hasNull ? null : sum / n;
    }

    /** 「不含当日」的前 window 个 volume（增量热路径先取分母再 push 今日量）。 */
    Double meanVolumeBeforePush(int window) {
        if (volumeWindow.size() < window) {
            return null;
        }
        double sum = 0;
        boolean hasNull = false;
        for (Double v : volumeWindow) {
            if (v == null) {
                hasNull = true;
            } else {
                sum += v;
            }
        }
        return hasNull ? null : sum / window;
    }
}
