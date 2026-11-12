package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 能力缺口「如实拒绝」收敛面：vendor 前端会调用、但本仓对应子系统整体未建的
 * 端点族，在此统一挂<b>具名拒绝</b>（400 + 指明缺的是什么面 + 可行的替代路径），
 * 而不是 404「No static resource」——用户看到的是「本部署没有这个能力」，
 * 不是「服务坏了」。
 *
 * <p>与 DORMANT/占位的边界：本族全部是上游<b>依赖未接入的数据维度</b>
 * （regime 状态机、行业/概念成分、板块映射、盘中订阅租约、 Guardian 实验室），
 * 不是「有数据面但没接线」。逐条判定依据见
 * docs/scattered-endpoint-closeout-2026-11-12.md。
 *
 * <p>注册表纪律：BizException 错误码未注册即缺省 400（GlobalExceptionHandler），
 * 本族全部走该缺省——它们是「能力不存在」而非「资源不存在」，语义同 400。
 */
@RestController
public class CapabilityGapsTspController {

    // ── 市场环境（regime）：ADR-0007——环境分组计算面（regime_history 落盘）
    //    本仓未建；/latest 与 /coverage 保持既有诚实形状，计算/查询面拒绝 ──

    /** GET /api/regime/history：状态历史未落盘 → 具名拒绝（区别于「查询成功但为空」）。 */
    @GetMapping("/api/regime/history")
    public Map<String, Object> regimeHistory() {
        throw regimeMissing();
    }

    /** GET /api/regime/states：同上。 */
    @GetMapping("/api/regime/states")
    public Map<String, Object> regimeStates() {
        throw regimeMissing();
    }

    /** GET /api/regime/phases：相位切分依赖 regime 状态序列，同上。 */
    @GetMapping("/api/regime/phases")
    public Map<String, Object> regimePhases() {
        throw regimeMissing();
    }

    /** GET /api/regime/mainline：主线轮动依赖 concept/industry rank 面，未接入。 */
    @GetMapping("/api/regime/mainline")
    public Map<String, Object> regimeMainline() {
        throw new BizException("REGIME-ML-001",
                "主线轮动依赖 concept/industry rank 面，本部署未接入");
    }

    /** POST /api/regime/recompute：无计算面可重算 → 具名拒绝（前端按钮给出原因）。 */
    @PostMapping("/api/regime/recompute")
    public Map<String, Object> regimeRecompute() {
        throw regimeMissing();
    }

    private static BizException regimeMissing() {
        return new BizException("REGIME-501",
                "市场环境（regime）状态机计算面本部署未建（ADR-0007：挖掘链路"
                        + " require_regime=false 恒定运行）；行情总览与个股分析不受影响");
    }

    // ── RPS 轮动 / 板块轮动：依赖行业/概念维度表与板块成分映射，
    //    本仓 instruments 目录只有 symbol/name/code/exchange/type/listing_date ──

    /** GET /api/rps/rotation：行业维度表未建 → 具名拒绝。 */
    @GetMapping("/api/rps/rotation")
    public Map<String, Object> rpsRotation() {
        throw rpsMissing();
    }

    /** POST /api/rps/rotation-analyze：同上。 */
    @PostMapping("/api/rps/rotation-analyze")
    public Map<String, Object> rpsRotationAnalyze(@RequestBody(required = false) Map<String, Object> body) {
        throw rpsMissing();
    }

    private static BizException rpsMissing() {
        return new BizException("RPS-501",
                "RPS 轮动需要行业/概念维度表与成分映射，本仓标的目录无该数据维度；"
                        + "个股相对强度可用因子页 RPS 因子替代");
    }

    /** GET /api/sector-rotation：板块成分映射未建 → 具名拒绝。 */
    @GetMapping("/api/sector-rotation")
    public Map<String, Object> sectorRotation() {
        throw new BizException("SECTOR-501",
                "板块轮动需要板块成分映射（行业/概念成分表），本部署未接入该数据维度");
    }

    // ── 盘中订阅租约：本仓 IntradayQuotePoller 按配置固定标的轮询，
    //    无「浏览器可见需求 → 服务端租约」通道；前端对失败静默容错 ──

    /**
     * PUT /api/intraday/subscriptions/{clientId}：租约面无需求登记表可写——
     * 返回 <b>成功空租约</b>（lease_seconds=0）而非报错：轮询面本就按配置运行，
     * 前端把 0 当「无增量供给」继续用快照面，比弹错误更接近真实。
     */
    @PutMapping("/api/intraday/subscriptions/{clientId}")
    public Map<String, Object> subscribe(@PathVariable String clientId,
                                         @RequestBody(required = false) Map<String, Object> body) {
        return Map.of("lease_seconds", 0);
    }

    /** DELETE /api/intraday/subscriptions/{clientId}：无租约可撤销 → 幂等成功。 */
    @DeleteMapping("/api/intraday/subscriptions/{clientId}")
    public Map<String, Object> unsubscribe(@PathVariable String clientId) {
        return Map.of("status", "released");
    }

    // ── 扩展运行时：扩展页/数据源插件包机制本部署未建（GET 列表族已在
    //    SettingsTabsTspController 诚实空形），运行态取包/管理面在此具名拒绝 ──

    /**
     * {@code * /api/ext-pages/{id}/bundle.js}：扩展页运行时包抽取链未建——
     * GET 单路由拒绝（前端 runtime 仅对已启用扩展页请求本面，空清单下不可达；
     * 覆盖 GET 即够，其余方法 Spring 回 405 亦是「能力不存在」的正确语义）。
     */
    @GetMapping("/api/ext-pages/{id}/bundle.js")
    public byte[] extPageBundle(@PathVariable String id) {
        throw new BizException("EXT-PAGE-501",
                "扩展页运行时包机制本部署未建（扩展页清单恒为空，正常路径不会请求本面）");
    }

    /** POST /api/extension-packages：裸 POST 无安装语义（安装链在 /install，已具名拒绝）。 */
    @PostMapping("/api/extension-packages")
    public Map<String, Object> extensionPackagesPost(@RequestBody(required = false) Map<String, Object> body) {
        throw new BizException("EXT-PKG-501",
                "扩展包机制本部署未建；清单恒为空（GET /api/extension-packages）");
    }

    /** POST /api/custom/source-packages/{name}/manage：空集定位 → 诚实 404。 */
    @PostMapping("/api/custom/source-packages/{name}/manage")
    public Map<String, Object> manageSourcePackage(@PathVariable String name) {
        throw new BizException("SOURCE-PKG-404", "数据源插件包不存在: " + name);
    }

    // ── 回测实验室报告：策略守护（Guardian）子系统整体未排期（产品决策挂起），
    //    其页面依赖的实验室报告面同族具名拒绝 ──

    /** GET /api/backtest/lab/report：守护/实验室面未排期 → 具名拒绝。 */
    @GetMapping("/api/backtest/lab/report")
    public Map<String, Object> labReport() {
        throw new BizException("LAB-501",
                "回测实验室报告属于策略守护（Guardian）子系统，本部署未排期；"
                        + "单策略回测与挖掘结果不受影响");
    }
}
