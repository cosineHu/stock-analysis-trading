package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.client.exception.SettingsPanelErrors;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 研究引擎作业（vendor v0.4.1 新增面，M100 占位）。
 *
 * <p><b>为什么是占位</b>：engine-jobs 是上游 tivelo 引擎的作业编排面——提交研究
 * 任务 → 预检（数据源快照校验）→ 排队 → 多节点工作流执行 → 出报告/快照/结果包。
 * 它依赖一个**独立的引擎进程**（上游是 Python polars 栈 + 授权 lease 校验），
 * 本仓既无该执行面也无 license 体系。真做等于重新实现一套引擎，不在本批范围。
 *
 * <p>本批做**如实拒绝**（PANEL-001 语义 400）：vendor 的「研究」页打开时看到
 * 诚实的「本部署未接入研究引擎」，而不是满屏 404。这比让页面半残更好——用户
 * 知道该功能在此部署不存在，不会反复尝试。
 *
 * <p>偏差登记见 {@code docs/upstream/checkpoint-2026-11-12.md} 补记一百八十。
 */
@RestController
@RequestMapping("/api/engine-jobs")
public class EngineJobsTspController {

    private static final String MSG =
            "研究引擎本部署未接入（需独立引擎进程 + 授权体系；策略挖掘/回测面仍可用）";

    /** GET /api/engine-jobs/schema：提交表单 schema。 */
    @GetMapping("/schema")
    public Map<String, Object> schema() {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** GET /api/engine-jobs/inputs：可用输入目录。 */
    @GetMapping("/inputs")
    public Map<String, Object> inputs() {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** GET /api/engine-jobs/price-views：价格口径选项。 */
    @GetMapping("/price-views")
    public Map<String, Object> priceViews() {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** POST /api/engine-jobs/inputs/price-variants：价格变体预览。 */
    @PostMapping("/inputs/price-variants")
    public Map<String, Object> priceVariants(@RequestBody(required = false) Map<String, Object> body) {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** POST /api/engine-jobs/preview：提交前预检。 */
    @PostMapping("/preview")
    public Map<String, Object> preview(@RequestBody(required = false) Map<String, Object> body) {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** GET /api/engine-jobs：作业列表。 */
    @GetMapping
    public Map<String, Object> list(@RequestParam(required = false) Integer limit) {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** POST /api/engine-jobs：提交作业。 */
    @PostMapping
    public Map<String, Object> submit(@RequestBody(required = false) Map<String, Object> body) {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** GET /api/engine-jobs/{id}：作业详情。 */
    @GetMapping("/{id}")
    public Map<String, Object> detail(@PathVariable String id) {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** GET /api/engine-jobs/{id}/plan：作业执行计划。 */
    @GetMapping("/{id}/plan")
    public Map<String, Object> plan(@PathVariable String id) {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** POST /api/engine-jobs/{id}/cancel：取消作业。 */
    @PostMapping("/{id}/cancel")
    public Map<String, Object> cancel(@PathVariable String id) {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** POST /api/engine-jobs/{id}/retry：重试作业。 */
    @PostMapping("/{id}/retry")
    public Map<String, Object> retry(@PathVariable String id) {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** GET /api/engine-jobs/{id}/reports/{nodeId}：节点研究报告。 */
    @GetMapping("/{id}/reports/{nodeId}")
    public Map<String, Object> report(@PathVariable String id, @PathVariable String nodeId) {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** GET /api/engine-jobs/{id}/results/{nodeId}.zip：节点结果包。 */
    @GetMapping("/{id}/results/{nodeId}.zip")
    public byte[] resultZip(@PathVariable String id, @PathVariable String nodeId) {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** GET /api/engine-jobs/{id}/snapshots/{nodeId}：节点快照摘要。 */
    @GetMapping("/{id}/snapshots/{nodeId}")
    public Map<String, Object> snapshot(@PathVariable String id, @PathVariable String nodeId) {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    // ── 定时计划（schedules）────────────────────────────────────────────

    /** GET /api/engine-jobs/schedules/schema：计划表单 schema。 */
    @GetMapping("/schedules/schema")
    public Map<String, Object> scheduleSchema() {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** GET /api/engine-jobs/schedules/calendar-presets：日历预设。 */
    @GetMapping("/schedules/calendar-presets")
    public Map<String, Object> calendarPresets() {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** GET /api/engine-jobs/schedules：计划列表。 */
    @GetMapping("/schedules")
    public Map<String, Object> schedules(@RequestParam(required = false) Integer limit) {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** POST /api/engine-jobs/schedules：新建计划。 */
    @PostMapping("/schedules")
    public Map<String, Object> createSchedule(@RequestBody(required = false) Map<String, Object> body) {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** GET /api/engine-jobs/schedules/{id}：计划详情。 */
    @GetMapping("/schedules/{id}")
    public Map<String, Object> schedule(@PathVariable String id) {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** GET /api/engine-jobs/schedules/{id}/calendar：计划日历。 */
    @GetMapping("/schedules/{id}/calendar")
    public Map<String, Object> scheduleCalendar(@PathVariable String id) {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** POST /api/engine-jobs/schedules/{id}/enabled：启停计划。 */
    @PostMapping("/schedules/{id}/enabled")
    public Map<String, Object> setScheduleEnabled(@PathVariable String id,
                                                 @RequestBody(required = false) Map<String, Object> body) {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** GET /api/engine-jobs/schedules/{id}/deliveries：投递记录。 */
    @GetMapping("/schedules/{id}/deliveries")
    public Map<String, Object> scheduleDeliveries(@PathVariable String id,
                                                  @RequestParam(required = false) Integer limit) {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }
}
