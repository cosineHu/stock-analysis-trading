package com.cosine.stock.app.ai.executor;

import com.cosine.stock.infrastructure.config.DataProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AI 报告存储（上游 {@code json_report_store.py} 对偶）。
 *
 * <p>重点锁三件：文件名必须与上游一致、超限裁最旧、坏文件降级为空。
 * 第一条是本仓实际存在的 bug——此前财务报告写的是 {@code ai_financial_reports.json}
 * 而上游是 {@code ai_reports.json}，读写落在不同文件上。
 */
final class AiReportStoreTest {

    private static AiReportStore store(Path dir) {
        DataProperties props = new DataProperties();
        props.setDir(dir.toString());
        return new AiReportStore(props);
    }

    /** 三个类的文件名必须与上游常量一致（写错文件名 = 列表永远看不到刚存的报告）。 */
    @Test
    void filenamesMatchUpstream() {
        assertThat(AiReportStore.Kind.FINANCIAL.filename).isEqualTo("ai_reports.json");
        assertThat(AiReportStore.Kind.STOCK.filename).isEqualTo("ai_stock_reports.json");
        assertThat(AiReportStore.Kind.MARKET_RECAP.filename).isEqualTo("ai_market_recaps.json");
        // 上限也照上游：财务/复盘 20、个股 50
        assertThat(AiReportStore.Kind.FINANCIAL.maxReports).isEqualTo(20);
        assertThat(AiReportStore.Kind.STOCK.maxReports).isEqualTo(50);
        assertThat(AiReportStore.Kind.MARKET_RECAP.maxReports).isEqualTo(20);
    }

    @Test
    void saveFillsIdAndCreatedAt(@TempDir Path tmp) {
        var saved = store(tmp).save(AiReportStore.Kind.FINANCIAL,
                Map.of("symbol", "600000.SH", "content", "正文"));
        assertThat(saved.get("id")).asString().startsWith("rpt_").contains("600000.SH");
        assertThat(saved.get("created_at")).asString().contains("T");
    }

    /** 列表按 created_at 降序（前端首条即最新）。 */
    @Test
    void listIsNewestFirst(@TempDir Path tmp) {
        var s = store(tmp);
        s.save(AiReportStore.Kind.FINANCIAL, Map.of("content", "旧", "created_at", "2026-01-01T00:00:00"));
        s.save(AiReportStore.Kind.FINANCIAL, Map.of("content", "新", "created_at", "2026-02-01T00:00:00"));
        assertThat(s.list(AiReportStore.Kind.FINANCIAL).get(0).get("content")).isEqualTo("新");
    }

    /** 超限丢最旧（不是丢最新）。 */
    @Test
    void overLimitDropsOldest(@TempDir Path tmp) {
        var s = store(tmp);
        int limit = AiReportStore.Kind.FINANCIAL.maxReports;
        for (int i = 0; i < limit + 3; i++) {
            // created_at 递增，最好的是最后一个
            s.save(AiReportStore.Kind.FINANCIAL,
                    Map.of("content", "第" + i, "created_at", String.format("2026-01-%02dT00:00:00", i + 1)));
        }
        var list = s.list(AiReportStore.Kind.FINANCIAL);
        assertThat(list).hasSize(limit);
        assertThat(list.get(0).get("content")).as("最新的必须留下").isEqualTo("第" + (limit + 2));
        assertThat(list.stream().map(r -> r.get("content")).toList())
                .as("最旧的三条被裁掉").doesNotContain("第0", "第1", "第2");
    }

    @Test
    void deleteRemovesOnlyMatching(@TempDir Path tmp) {
        var s = store(tmp);
        var a = s.save(AiReportStore.Kind.STOCK, Map.of("content", "A"));
        s.save(AiReportStore.Kind.STOCK, Map.of("content", "B"));
        assertThat(s.delete(AiReportStore.Kind.STOCK, String.valueOf(a.get("id")))).isTrue();
        assertThat(s.list(AiReportStore.Kind.STOCK)).hasSize(1);
        assertThat(s.delete(AiReportStore.Kind.STOCK, "nope")).isFalse();
    }

    /** 坏 JSON 降级为空表——一份损坏的报告文件不该让整页打不开。 */
    @Test
    void corruptFileDegradesToEmpty(@TempDir Path tmp) throws Exception {
        var s = store(tmp);
        Files.createDirectories(tmp.resolve("user_data"));
        Files.writeString(tmp.resolve("user_data").resolve("ai_reports.json"), "{not json");
        assertThat(s.list(AiReportStore.Kind.FINANCIAL)).isEmpty();
    }

    /** 三类报告互不干扰（同一 user_data 目录下各自的文件）。 */
    @Test
    void kindsAreIsolated(@TempDir Path tmp) {
        var s = store(tmp);
        s.save(AiReportStore.Kind.FINANCIAL, Map.of("content", "财务"));
        s.save(AiReportStore.Kind.MARKET_RECAP, Map.of("content", "复盘"));
        assertThat(s.list(AiReportStore.Kind.FINANCIAL)).hasSize(1);
        assertThat(s.list(AiReportStore.Kind.STOCK)).isEmpty();
        assertThat(s.list(AiReportStore.Kind.MARKET_RECAP)).hasSize(1);
    }
}
