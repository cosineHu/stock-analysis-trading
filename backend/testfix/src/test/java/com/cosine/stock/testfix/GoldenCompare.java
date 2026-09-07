package com.cosine.stock.testfix;

import java.util.ArrayList;
import java.util.List;

/**
 * golden 对拍比对 runner（票01，spec Testing Decisions S4 / INTEGRATION-PLAN §12.6）。
 *
 * <p>比对规则：
 * <ul>
 *   <li><b>列发现</b>：以期望表 schema 为准；actual 缺失期望列记为差异，
 *       actual 多出的列不参与比对（Java 侧中间列允许存在）；</li>
 *   <li><b>行键</b>：(symbol|date)；expected 有而 actual 无 → 缺失行，反之 → 多余行；</li>
 *   <li><b>数值</b>：浮点相对容差（默认 1e-9，system property
 *       {@code testfix.golden.tolerance} 可配），另设 1e-12 绝对下限容纳近零浮点噪声；</li>
 *   <li><b>NaN/null 等价</b>：期望或实际任一侧为 null/NaN 时，另一侧同为
 *       null/NaN 则等价（TSP 窗口不足=null 语义），否则差异；</li>
 *   <li><b>字符串/日期</b>：精确相等。</li>
 * </ul>
 *
 * <p>差异报告：按「列缺失 / 缺失行 / 多余行 / 值差异」分组，前
 * {@code testfix.golden.max.diffs}（默认 20）条随断言消息抛出，
 * 每条含 列名、行键(symbol date)、expected、actual、delta。
 */
public final class GoldenCompare {

    public static final String TOLERANCE_PROPERTY = "testfix.golden.tolerance";
    public static final String MAX_DIFFS_PROPERTY = "testfix.golden.max.diffs";
    static final double DEFAULT_TOLERANCE = 1e-9;
    static final double ABS_FLOOR = 1e-12;
    static final int DEFAULT_MAX_DIFFS = 20;

    private GoldenCompare() {
    }

    /** 断言 actual 与期望逐列逐行一致；不一致抛出携带可读差异报告的 AssertionError。 */
    public static void assertMatches(GoldenTable expected, GoldenTable actual) {
        List<String> report = new ArrayList<>();
        compare(expected, actual, report);
        if (!report.isEmpty()) {
            throw new AssertionError(format(report));
        }
    }

    /** 只收集差异不抛断言（差异注入测试/诊断用）。 */
    static void compare(GoldenTable expected, GoldenTable actual, List<String> report) {
        for (String column : expected.columns()) {
            if (!actual.columns().contains(column)) {
                report.add("[column] actual 缺少期望列: " + column);
            }
        }

        List<String> missingRows = new ArrayList<>();
        List<String> extraRows = new ArrayList<>();
        for (String key : expected.keys()) {
            if (!actual.keys().contains(key)) {
                missingRows.add(key);
            }
        }
        for (String key : actual.keys()) {
            if (!expected.keys().contains(key)) {
                extraRows.add(key);
            }
        }
        for (String key : missingRows) {
            report.add("[row] actual 缺失期望行: " + key);
        }
        for (String key : extraRows) {
            report.add("[row] actual 多余行: " + key);
        }

        double tol = tolerance();
        for (String key : expected.keys()) {
            if (!actual.keys().contains(key)) {
                continue;
            }
            for (String column : expected.columns()) {
                if (!actual.columns().contains(column)) {
                    continue;
                }
                Object e = expected.value(key, column);
                Object a = actual.value(key, column);
                String mismatch = mismatch(key, column, e, a, tol);
                if (mismatch != null) {
                    report.add(mismatch);
                }
            }
        }
    }

    /** null/NaN/数值容差/字符串相等 的单值比对；一致返回 null，否则返回差异描述。 */
    private static String mismatch(String key, String column, Object e, Object a, double tol) {
        boolean eNullish = nullish(e);
        boolean aNullish = nullish(a);
        if (eNullish || aNullish) {
            if (eNullish && aNullish) {
                return null;
            }
            return "[value] " + column + " " + key + ": expected=" + render(e)
                    + ", actual=" + render(a) + " (null/NaN 语义不等价)";
        }
        if (e instanceof Number en && a instanceof Number an) {
            double ev = en.doubleValue();
            double av = an.doubleValue();
            if (ev == av || Math.abs(ev - av) <= ABS_FLOOR
                    || Math.abs(ev - av) / Math.max(Math.abs(ev), Math.abs(av)) <= tol) {
                return null;
            }
            double rel = Math.abs(ev - av) / Math.max(Math.abs(ev), Math.abs(av));
            return "[value] " + column + " " + key + ": expected=" + render(e)
                    + ", actual=" + render(a)
                    + ", delta=" + (av - ev) + " (rel " + rel + " > " + tol + ")";
        }
        if (e.equals(a)) {
            return null;
        }
        return "[value] " + column + " " + key + ": expected=" + render(e)
                + ", actual=" + render(a);
    }

    private static boolean nullish(Object v) {
        return v == null || (v instanceof Double d && d.isNaN());
    }

    private static String render(Object v) {
        if (v == null) {
            return "null";
        }
        if (v instanceof Double d && d.isNaN()) {
            return "NaN";
        }
        // Double#toString 已是最短十进制表示（1501.2、5.0）
        return String.valueOf(v);
    }

    private static String format(List<String> report) {
        int maxDiffs = maxDiffs();
        StringBuilder sb = new StringBuilder("golden 对拍失败: 共 ").append(report.size())
                .append(" 处差异，报告前 ").append(Math.min(maxDiffs, report.size()))
                .append('/').append(report.size()).append(" 条 (tolerance=")
                .append(tolerance()).append("):");
        report.stream().limit(maxDiffs).forEach(line -> sb.append("\n  ").append(line));
        return sb.toString();
    }

    static double tolerance() {
        String p = System.getProperty(TOLERANCE_PROPERTY);
        if (p == null || p.isBlank()) {
            return DEFAULT_TOLERANCE;
        }
        try {
            return Double.parseDouble(p);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid " + TOLERANCE_PROPERTY + ": " + p, e);
        }
    }

    static int maxDiffs() {
        String p = System.getProperty(MAX_DIFFS_PROPERTY);
        if (p == null || p.isBlank()) {
            return DEFAULT_MAX_DIFFS;
        }
        try {
            return Integer.parseInt(p);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid " + MAX_DIFFS_PROPERTY + ": " + p, e);
        }
    }
}
