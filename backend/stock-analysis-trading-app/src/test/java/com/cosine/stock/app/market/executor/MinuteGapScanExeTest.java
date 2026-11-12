package com.cosine.stock.app.market.executor;

import com.cosine.stock.infrastructure.config.DataProperties;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 分钟数据体检（上游 {@code minute_gaps.py} 对偶）。
 *
 * <p>这里只测纯判定逻辑（容差阈值、盘中折算、空分区），不造 parquet——
 * 造 parquet 的成本高、且判定逻辑本身是这套代码最容易算错的地方。
 */
final class MinuteGapScanExeTest {

    private static MinuteGapScanExe exe(Path dir) {
        DataProperties props = new DataProperties();
        props.setDir(dir.toString());
        return new MinuteGapScanExe(props);
    }

    /** 历史日期一律按 240 根为满。 */
    @Test
    void historicalDateExpectsFullDay() {
        var scan = exe(Path.of("build", "unused"));
        assertThat(scan.expectedBars(LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(3)))
                .isEqualTo(MinuteGapScanExe.FULL_DAY_BARS);
    }

    /** 未来日期不参与判定（返回 0，扫描时跳过该分区）。 */
    @Test
    void futureDateIsNotJudged() {
        var scan = exe(Path.of("build", "unused"));
        assertThat(scan.expectedBars(LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(1)))
                .isZero();
    }

    /** 容差 0.9：216 根算完整，215 根才算缺口——这条最容易写错成「240 才满」。 */
    @Test
    void toleranceIsNinetyPercentNotHundred() {
        int threshold = (int) Math.floor(MinuteGapScanExe.FULL_DAY_BARS * MinuteGapScanExe.COMPLETE_RATIO);
        assertThat(threshold).isEqualTo(216);
        // 缺 24 根（只到 216）仍判完整；缺 25 根（215）才报缺口
        assertThat(216 >= threshold).isTrue();
        assertThat(215 >= threshold).isFalse();
    }

    /** 空数据目录：扫描回空报告而不是抛错（用户第一次打开体检面板）。 */
    @Test
    void emptyDataDirYieldsEmptyReport(@org.junit.jupiter.api.io.TempDir Path tmp) throws Exception {
        Files.createDirectories(tmp.resolve("kline_minute"));
        var report = exe(tmp).scan(List.of(), List.of(), 2000);
        assertThat(report.status()).isEqualTo("ok");
        assertThat(report.gaps()).isEmpty();
        assertThat(report.summaryByDate()).isEmpty();
        assertThat(report.scannedDates()).isZero();
    }

    /** 目录不存在也不抛（首次部署还没落过分钟数据）。 */
    @Test
    void missingDirDoesNotThrow(@org.junit.jupiter.api.io.TempDir Path tmp) {
        var report = exe(tmp).scan(List.of(), List.of(), 100);
        assertThat(report.gaps()).isEmpty();
        assertThat(report.truncated()).isFalse();
    }

    /** limit 超过上限时被截到 MAX_GAP_ROWS（响应体积保护）。 */
    @Test
    void limitIsCapped(@org.junit.jupiter.api.io.TempDir Path tmp) {
        var report = exe(tmp).scan(List.of(), List.of(), 999_999);
        assertThat(report.limit()).isEqualTo(MinuteGapScanExe.MAX_GAP_ROWS);
    }
}
