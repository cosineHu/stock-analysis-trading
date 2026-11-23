package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.client.exception.SettingsPanelErrors;

import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 自定义图表指标库（vendor v0.4.1 新增面，M100 占位）。
 *
 * <p><b>为什么是占位</b>：上游 v0.4.1 引入的 chart-indicators 族分两半——
 * <ul>
 *   <li><b>纯数据面</b>（library 读写 / import / export）：JSON 存储 + revision
 *       乐观锁，本仓可做；</li>
 *   <li><b>计算面</b>（compile / evaluate）：需要表达式引擎（上游是 Python
 *       polars + TDX 公式解释器），本仓无对应执行面。</li>
 * </ul>
 * 本批先把两端都做成**如实拒绝**（PANEL-001 语义 400），让 vendor 的指标管理页
 * 打开时看到诚实的「本部署未接入」而非 404 噪音。纯数据面真做留待专项批次
 * （契约已在 {@code frontend/src/lib/custom-chart-indicators.ts}）。
 *
 * <p>与既有口径一致：{@link SettingsPanelErrors#panelDisabled} 是「机制未建」的
 * 标准拒绝（400 + PANEL-001），不是 404——前者说明「本部署不支持」，后者会被
 * 前端当成「资源不存在」去重试。
 */
@RestController
@RequestMapping("/api/chart-indicators")
public class ChartIndicatorsTspController {

    /** GET /api/chart-indicators/library：指标库读取（上游回 {library, revision, presets}）。 */
    @GetMapping("/library")
    public Map<String, Object> library() {
        throw SettingsPanelErrors.panelDisabled(
                "自定义图表指标库本部署未接入（表达式引擎未建；内置指标仍可用）");
    }

    /** PUT /api/chart-indicators/library：指标库保存（revision 乐观锁）。 */
    @PutMapping("/library")
    public Map<String, Object> saveLibrary(@RequestBody(required = false) Map<String, Object> body) {
        throw SettingsPanelErrors.panelDisabled(
                "自定义图表指标库本部署未接入（表达式引擎未建；内置指标仍可用）");
    }

    /** POST /api/chart-indicators/compile：公式编译校验（需表达式引擎）。 */
    @PostMapping("/compile")
    public Map<String, Object> compile(@RequestBody(required = false) Map<String, Object> body) {
        throw SettingsPanelErrors.panelDisabled(
                "指标公式编译本部署未接入（需表达式引擎）");
    }

    /** POST /api/chart-indicators/evaluate：指标求值（需表达式引擎）。 */
    @PostMapping("/evaluate")
    public Map<String, Object> evaluate(@RequestBody(required = false) Map<String, Object> body) {
        throw SettingsPanelErrors.panelDisabled(
                "指标求值本部署未接入（需表达式引擎）");
    }

    /** POST /api/chart-indicators/export：导出指标包（依赖 library 读取面）。 */
    @PostMapping("/export")
    public Map<String, Object> export(@RequestBody(required = false) Map<String, Object> body) {
        throw SettingsPanelErrors.panelDisabled(
                "指标导出本部署未接入（指标库未建）");
    }

    /** POST /api/chart-indicators/import：导入指标包（依赖 library 写入面）。 */
    @PostMapping("/import")
    public Map<String, Object> importPack(@RequestBody(required = false) Map<String, Object> body) {
        throw SettingsPanelErrors.panelDisabled(
                "指标导入本部署未接入（指标库未建）");
    }
}
