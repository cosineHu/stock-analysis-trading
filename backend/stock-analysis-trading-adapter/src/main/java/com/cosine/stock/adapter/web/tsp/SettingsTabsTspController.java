package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.SettingsPanelErrors;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 设置页新五页签 parity 面（上游 Settings.tsx TABS：api-tokens / import /
 * definitions / pages / about；about 仅消费既有 /api/data/version + 浏览器侧
 * GitHub Releases 直连，无后端缺口）。
 *
 * <p>口径与 {@link SystemTspController} 的 analysisMenus/capabilityMatrix 先例
 * 一致：<b>有真实数据面的做真实现；无数据面的做诚实空形</b>——GET 只读面返回
 * 契约形状的空集，机制性写操作如实语义拒绝（BizException 400，非 404 噪音），
 * 空集存储按 id 定位一律诚实 404（{@code PANEL-NF}，已登记 ErrorHttpStatus）。
 * 绝不编造数据。
 *
 * <p>本仓对应机制现状：无 tsp_ scope token 存储（M10a BearerTokenFilter 为
 * JWT 设备令牌，非开放层 token）；无页面插件运行时（RuntimePagePack 上传/
 * 编译链）；无统一定义目录与冒烟编译链；无仓位策略定义存储；无扩展包/
 * 源码包安装机制；无配置备份打包链。以上均为上游文件机制，本仓数据面在
 * DB/parquet，不虚报可导入内容。
 */
@RestController
public class SettingsTabsTspController {

    // ── api-tokens 页签（开放接口）：管理面仅 UI 会话可达（anyRequest.authenticated 收口）──

    /** GET /api/settings/api-tokens：无 token 存储 → 诚实空表。 */
    @GetMapping("/api/settings/api-tokens")
    public Map<String, Object> apiTokens() {
        return Map.of("tokens", List.of());
    }

    /** POST /api/settings/api-tokens：无签发面（无存储与开放层网关）→ 如实拒绝。 */
    @PostMapping("/api/settings/api-tokens")
    public Map<String, Object> createApiToken() {
        throw SettingsPanelErrors.panelDisabled(
                "本部署未开放 API Token 签发（无 tsp_ token 存储与开放层网关）");
    }

    /** DELETE /api/settings/api-tokens/{id}：空集定位 → 诚实 404。 */
    @DeleteMapping("/api/settings/api-tokens/{id}")
    public Map<String, Object> revokeApiToken(@PathVariable String id) {
        throw SettingsPanelErrors.panelNotFound("API Token", id);
    }

    // ── 设置页其余零散面（2026-11-12 端点复核对齐后补齐，消除 404 噪音）──

    /**
     * POST /api/settings/onboarding/complete：标记首启向导完成。
     *
     * <p>本仓 {@code GET /api/settings} 的 {@code onboarding_completed} 恒 true（单机部署
     * 无首启向导语义），所以这里如实回 {@code ok=true, onboarding_completed=true}——
     * 与 GET 口径一致，不是谎报「刚记下了你的选择」。
     */
    @PostMapping("/api/settings/onboarding/complete")
    public Map<String, Object> completeOnboarding() {
        return Map.of("ok", true, "onboarding_completed", true);
    }

    /**
     * DELETE /api/settings/tickflow-key：清除 TickFlow Key。
     *
     * <p>POST 保存已如实拒绝（本部署 none 档不消费 TickFlow Key）。删除面对偶处理：
     * 没有可清的东西，回「已清除」反而是假话——如实拒绝，语义与 POST 一致。
     */
    @DeleteMapping("/api/settings/tickflow-key")
    public Map<String, Object> deleteTickflowKey() {
        throw new BizException("SETTINGS-TF-001", "本部署为 local/none 档，不消费 TickFlow Key，无可清除");
    }

    /** GET /api/settings/sound-packs：自定义提示音目录未建 → 诚实空清单。 */
    @GetMapping("/api/settings/sound-packs")
    public Map<String, Object> soundPacks() {
        return Map.of("packs", List.of());
    }

    /** POST /api/settings/sound-packs：提示音上传/解码链未建 → 如实拒绝。 */
    @PostMapping("/api/settings/sound-packs")
    public Map<String, Object> uploadSoundPack() {
        throw SettingsPanelErrors.panelDisabled("自定义提示音目录本部署未建");
    }

    /** DELETE /api/settings/sound-packs/{name}：空集定位 → 诚实 404。 */
    @DeleteMapping("/api/settings/sound-packs/{name}")
    public Map<String, Object> deleteSoundPack(@PathVariable String name) {
        throw SettingsPanelErrors.panelNotFound("提示音包", name);
    }

    /** GET /api/settings/sound-packs/{name}/file：空集定位 → 诚实 404（前端回落内置音）。 */
    @GetMapping("/api/settings/sound-packs/{name}/file")
    public byte[] soundPackFile(@PathVariable String name) {
        throw SettingsPanelErrors.panelNotFound("提示音包", name);
    }

    /**
     * GET/PUT /api/settings/emotion-score/config：情绪评分口径。
     *
     * <p>本仓无情绪评分子系统（市场温度另有 {@code market_temperature_weights} 面）。
     * GET 回出厂默认形状（{@code config: null} = 未自定义，前端据此渲染默认表单），
     * PUT 如实拒绝——存下一个「自定义口径」而没有计算面消费它，等于没说。
     */
    @GetMapping("/api/settings/emotion-score/config")
    public Map<String, Object> emotionScoreConfig() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("config", null);
        body.put("default", null);
        return body;
    }

    @PutMapping("/api/settings/emotion-score/config")
    public Map<String, Object> saveEmotionScoreConfig() {
        throw SettingsPanelErrors.panelDisabled("情绪评分子系统本部署未建（市场温度口径另见 weights 面）");
    }

    /**
     * GET /api/settings/ai/sponsor-models：赞助商模型清单。
     *
     * <p>本仓无赞助商概念（{@code lib/sponsor-discount.ts} 读它做折扣展示，空数组即
     * 不展示优惠，前端有 fallback 不会崩）。诚实空清单胜过编造模型名。
     */
    @GetMapping("/api/settings/ai/sponsor-models")
    public Map<String, Object> sponsorModels() {
        return Map.of("models", List.of(), "items", List.of());
    }

    /** POST /api/settings/data-sources：自定义数据源写入面未建 → 如实拒绝。 */
    @PostMapping("/api/settings/data-sources")
    public Map<String, Object> saveDataSource() {
        throw SettingsPanelErrors.panelDisabled("自定义数据源写入面本部署未建（数据源由 env 固定）");
    }

    /** GET /api/settings/data-sources/{name}：自定义源空集定位 → 诚实 404。 */
    @GetMapping("/api/settings/data-sources/{name}")
    public Map<String, Object> dataSource(@PathVariable String name) {
        throw SettingsPanelErrors.panelNotFound("自定义数据源", name);
    }

    /** DELETE /api/settings/data-sources/{name}：同上。 */
    @DeleteMapping("/api/settings/data-sources/{name}")
    public Map<String, Object> deleteDataSource(@PathVariable String name) {
        throw SettingsPanelErrors.panelNotFound("自定义数据源", name);
    }

    /** POST/DELETE /api/settings/plugins/{name}/install：插件安装链未建 → 如实拒绝。 */
    @PostMapping("/api/settings/plugins/{name}/install")
    public Map<String, Object> installPlugin(@PathVariable String name) {
        throw SettingsPanelErrors.panelDisabled("数据源插件安装链本部署未建（npm 子进程面）");
    }

    @DeleteMapping("/api/settings/plugins/{name}/install")
    public Map<String, Object> uninstallPlugin(@PathVariable String name) {
        throw SettingsPanelErrors.panelDisabled("数据源插件安装链本部署未建（npm 子进程面）");
    }

    /** DELETE /api/settings/plugin-key/{plugin}：插件面未建 → 如实拒绝。 */
    @DeleteMapping("/api/settings/plugin-key/{plugin}")
    public Map<String, Object> clearPluginKey(@PathVariable String plugin) {
        throw SettingsPanelErrors.panelDisabled("数据源插件密钥面本部署未建");
    }

    /**
     * POST /api/settings/test_endpoint 与 /api/settings/switch_endpoint：
     * 上游用于切换 TickFlow 服务端点。本部署只接固定 env 端点，切换会真的改全局
     * 出网地址——不支持，且不可静默接受。
     *
     * <p>test_endpoint 可直接测连通性（无状态），但它的入参 URL 与 switch 是同一套
     * 「可切换端点」语义；只测不切会让用户以为能切。两个都拒绝，指向 AI 探测端点
     * 作为「只想测连通性」的替代。
     */
    @PostMapping("/api/settings/test_endpoint")
    public Map<String, Object> testEndpoint() {
        throw new BizException("SETTINGS-EP-001",
                "本部署数据源端点由 env 固定，不支持切换（要测 AI 连通性请用 /api/settings/ai/test）");
    }

    @PostMapping("/api/settings/switch_endpoint")
    public Map<String, Object> switchEndpoint() {
        throw new BizException("SETTINGS-EP-001",
                "本部署数据源端点由 env 固定，不支持运行时切换");
    }

    // ── definitions 页签：统一定义目录（信号+因子）与逐条冒烟 ──

    /** GET /api/definitions：目录存储未建 → 诚实空目录（不因坏定义失败的隔离形状由上游保证）。 */
    @GetMapping("/api/definitions")
    public Map<String, Object> definitions() {
        return Map.of("items", List.of());
    }

    /** POST /api/definitions/smoke：冒烟链（校验→编译→依赖解析）未建 → 如实拒绝。 */
    @PostMapping("/api/definitions/smoke")
    public Map<String, Object> definitionsSmoke() {
        throw SettingsPanelErrors.panelDisabled("统一定义目录与冒烟编译链本部署未建");
    }

    /** GET /api/definitions/resources：可迁移资源清单 → 诚实空表。 */
    @GetMapping("/api/definitions/resources")
    public Map<String, Object> definitionResources() {
        return Map.of("items", List.of());
    }

    /** POST /api/definitions/resources/inspect：资源包解析链未建 → 如实拒绝。 */
    @PostMapping("/api/definitions/resources/inspect")
    public Map<String, Object> definitionResourcesInspect() {
        throw SettingsPanelErrors.panelDisabled("资源迁移机制本部署未建");
    }

    /** POST /api/definitions/resources/export/preview：同上。 */
    @PostMapping("/api/definitions/resources/export/preview")
    public Map<String, Object> definitionResourcesExportPreview() {
        throw SettingsPanelErrors.panelDisabled("资源迁移机制本部署未建");
    }

    /** POST /api/definitions/resources/export：同上。 */
    @PostMapping("/api/definitions/resources/export")
    public byte[] definitionResourcesExport() {
        throw SettingsPanelErrors.panelDisabled("资源迁移机制本部署未建");
    }

    /** POST /api/definitions/resources/apply：同上（应用侧不虚报导入计数）。 */
    @PostMapping("/api/definitions/resources/apply")
    public Map<String, Object> definitionResourcesApply() {
        throw SettingsPanelErrors.panelDisabled("资源迁移机制本部署未建");
    }

    // ── definitions 页签 · 仓位策略面板（PositionPoliciesPanel）──

    /** GET /api/backtest/position-policies：策略定义存储未建 → 诚实空表 + 空 errors。 */
    @GetMapping("/api/backtest/position-policies")
    public Map<String, Object> positionPolicies() {
        return Map.of("policies", List.of(), "errors", Map.of());
    }

    /** GET /api/backtest/position-policies/templates：内置模板面未建 → 诚实空表。 */
    @GetMapping("/api/backtest/position-policies/templates")
    public Map<String, Object> positionPolicyTemplates() {
        return Map.of("templates", List.of());
    }

    /** GET /api/backtest/position-policies/{id}：空集定位 → 诚实 404。 */
    @GetMapping("/api/backtest/position-policies/{id}")
    public Map<String, Object> positionPolicy(@PathVariable String id) {
        throw SettingsPanelErrors.panelNotFound("仓位策略", id);
    }

    /** POST /api/backtest/position-policies：无存储与校验链 → 如实拒绝。 */
    @PostMapping("/api/backtest/position-policies")
    public Map<String, Object> savePositionPolicy() {
        throw SettingsPanelErrors.panelDisabled("仓位策略定义存储本部署未建");
    }

    /** POST /api/backtest/position-policies/validate：校验+冒烟链未建 → 如实拒绝。 */
    @PostMapping("/api/backtest/position-policies/validate")
    public Map<String, Object> validatePositionPolicy() {
        throw SettingsPanelErrors.panelDisabled("仓位策略校验/冒烟链本部署未建");
    }

    /** DELETE /api/backtest/position-policies/{id}：空集定位 → 诚实 404。 */
    @DeleteMapping("/api/backtest/position-policies/{id}")
    public Map<String, Object> deletePositionPolicy(@PathVariable String id) {
        throw SettingsPanelErrors.panelNotFound("仓位策略", id);
    }

    // ── pages 页签 · 菜单与页面（MenuSettings / ExtPages）──

    /** POST /api/analysis-menus/reorder（上游 api.ts 为 POST；本仓既有 PUT 为旧契约，
     *  双法并存互不破坏）：菜单恒空 → 重排幂等 no-op，返回上游 {items} 形状。 */
    @PostMapping("/api/analysis-menus/reorder")
    public Map<String, Object> analysisMenusReorderPost() {
        return Map.of("items", List.of());
    }

    /** GET /api/analysis-menus/{id}：菜单恒空 → 定位诚实 404。 */
    @GetMapping("/api/analysis-menus/{id}")
    public Map<String, Object> analysisMenu(@PathVariable String id) {
        throw SettingsPanelErrors.panelNotFound("分析菜单", id);
    }

    /** POST /api/analysis-menus/{id}：菜单持久化未建（无 ext_data 维度面可挂）→ 如实拒绝。 */
    @PostMapping("/api/analysis-menus/{id}")
    public Map<String, Object> saveAnalysisMenu(@PathVariable String id) {
        throw SettingsPanelErrors.panelDisabled("分析菜单持久化本部署未建（无 ext_data 维度面）");
    }

    /** DELETE /api/analysis-menus/{id}：空集定位 → 诚实 404。 */
    @DeleteMapping("/api/analysis-menus/{id}")
    public Map<String, Object> deleteAnalysisMenu(@PathVariable String id) {
        throw SettingsPanelErrors.panelNotFound("分析菜单", id);
    }

    // PUT /api/settings/preferences/nav-order 与 nav-hidden 已改由
    // SystemTspController#writePreference（{slug} 通配）统一承接。
    //
    // 原先这里如实拒绝，理由是「本部署导航为固定投影」——**理由不成立**：
    // vendor Layout.tsx 的 navItems 就是按 prefs?.nav_order 重排、按 nav_hidden
    // 隐藏的，值存下来界面真会变。旧实现让「菜单设置」页保存后毫无效果，
    // 而且给出的原因是错的。现改为一并落库。

    // ── pages 页签 · 页面插件（RuntimePagePack 运行时）与 pages-admin ──

    /** GET /api/ext-pages：页面插件运行时未建 → 诚实空清单（裸数组，上游 RuntimePagePack[]）。 */
    @GetMapping("/api/ext-pages")
    public List<Map<String, Object>> extPages() {
        return List.of();
    }

    /** GET /api/ext-pages/import-source/namespaces：源码扩展机制未建 → 诚实空表。 */
    @GetMapping("/api/ext-pages/import-source/namespaces")
    public List<String> extPagesSourceNamespaces() {
        return List.of();
    }

    /** POST /api/ext-pages/upload：页面包上传/加载契约链未建 → 如实拒绝。 */
    @PostMapping("/api/ext-pages/upload")
    public Map<String, Object> extPagesUpload() {
        throw SettingsPanelErrors.panelDisabled("页面插件运行时本部署未建");
    }

    /** POST /api/ext-pages/import-source：esbuild 编译链未建 → 如实拒绝。 */
    @PostMapping("/api/ext-pages/import-source")
    public Map<String, Object> extPagesImportSource() {
        throw SettingsPanelErrors.panelDisabled("源码页面编译链（esbuild）本部署未建");
    }

    /** POST /api/ext-pages/import-source/from-project：同上。 */
    @PostMapping("/api/ext-pages/import-source/from-project")
    public Map<String, Object> extPagesImportFromProject() {
        throw SettingsPanelErrors.panelDisabled("源码页面编译链（esbuild）本部署未建");
    }

    /** PUT /api/ext-pages/{id}/manifest：空集定位 → 诚实 404。 */
    @PutMapping("/api/ext-pages/{id}/manifest")
    public Map<String, Object> extPagesPutManifest(@PathVariable String id) {
        throw SettingsPanelErrors.panelNotFound("页面插件", id);
    }

    /** PUT /api/ext-pages/{id}/enabled：空集定位 → 诚实 404。 */
    @PutMapping("/api/ext-pages/{id}/enabled")
    public Map<String, Object> extPagesPutEnabled(@PathVariable String id) {
        throw SettingsPanelErrors.panelNotFound("页面插件", id);
    }

    /** DELETE /api/ext-pages/{id}：空集定位 → 诚实 404。 */
    @DeleteMapping("/api/ext-pages/{id}")
    public Map<String, Object> extPagesDelete(@PathVariable String id) {
        throw SettingsPanelErrors.panelNotFound("页面插件", id);
    }

    /** DELETE /api/pages-admin/source-extensions/{namespace}：源码部署专属（物理删除
     *  frontend/src/custom/&lt;ns&gt;/），本部署无源码扩展 → 如实拒绝。 */
    @DeleteMapping("/api/pages-admin/source-extensions/{namespace}")
    public Map<String, Object> pageAdminDeleteSourceExtension(@PathVariable String namespace) {
        throw SettingsPanelErrors.panelDisabled("源码扩展删除仅源码部署可用，本部署无源码扩展");
    }

    /** GET /api/pages-admin/backups/{filename}：无页面备份产物 → 如实拒绝。 */
    @GetMapping("/api/pages-admin/backups/{filename}")
    public byte[] pageAdminBackup(@PathVariable String filename,
                                  @RequestParam(required = false) String categories) {
        throw SettingsPanelErrors.panelNotFound("页面备份", filename);
    }

    // ── import 页签 · 扩展包（ManagedExtensionPackage）──

    /** GET /api/extension-packages：扩展包机制未建 → 诚实空清单（裸数组）。 */
    @GetMapping("/api/extension-packages")
    public List<Map<String, Object>> extensionPackages() {
        return List.of();
    }

    /** POST /api/extension-packages/install：安装/暂存链未建 → 如实拒绝。 */
    @PostMapping("/api/extension-packages/install")
    public Map<String, Object> installExtensionPackage() {
        throw SettingsPanelErrors.panelDisabled("扩展包机制本部署未建");
    }

    /** POST /api/extension-packages/frontend：配套前端抽取链未建 → 如实拒绝。 */
    @PostMapping("/api/extension-packages/frontend")
    public byte[] extensionPackageFrontend() {
        throw SettingsPanelErrors.panelDisabled("扩展包机制本部署未建");
    }

    /** POST /api/extension-packages/{id}/manage：空集定位 → 诚实 404。 */
    @PostMapping("/api/extension-packages/{id}/manage")
    public Map<String, Object> manageExtensionPackage(@PathVariable String id) {
        throw SettingsPanelErrors.panelNotFound("扩展包", id);
    }

    // ── import 页签 · 导入中心（import-center）与源码包 ──

    /** POST /api/import-center/inspect：文件识别链未建 → 如实拒绝。 */
    @PostMapping("/api/import-center/inspect")
    public Map<String, Object> importCenterInspect() {
        throw SettingsPanelErrors.panelDisabled("导入中心识别/安装链本部署未建");
    }

    /** POST /api/import-center/page：页面包安装链未建 → 如实拒绝。 */
    @PostMapping("/api/import-center/page")
    public Map<String, Object> importCenterPage() {
        throw SettingsPanelErrors.panelDisabled("导入中心识别/安装链本部署未建");
    }

    /** POST /api/import-center/project：项目源码页面链未建 → 如实拒绝。 */
    @PostMapping("/api/import-center/project")
    public Map<String, Object> importCenterProject() {
        throw SettingsPanelErrors.panelDisabled("导入中心识别/安装链本部署未建");
    }

    /** POST /api/custom/source-packages/inspect：数据源插件包机制未建 → 如实拒绝。 */
    @PostMapping("/api/custom/source-packages/inspect")
    public Map<String, Object> sourcePackageInspect() {
        throw SettingsPanelErrors.panelDisabled("数据源插件包机制本部署未建");
    }

    /** POST /api/custom/source-packages/install：同上。 */
    @PostMapping("/api/custom/source-packages/install")
    public Map<String, Object> sourcePackageInstall() {
        throw SettingsPanelErrors.panelDisabled("数据源插件包机制本部署未建");
    }

    // ── import 页签 · 配置备份（config-backup）──

    /** GET /api/config-backup/export：备份打包链未建 → 如实拒绝（不虚报空备份）。 */
    @GetMapping("/api/config-backup/export")
    public byte[] configBackupExport(@RequestParam(required = false) String categories) {
        throw SettingsPanelErrors.panelDisabled("配置备份打包链本部署未建");
    }

    /** POST /api/config-backup/inspect：备份解析链未建 → 如实拒绝。 */
    @PostMapping("/api/config-backup/inspect")
    public Map<String, Object> configBackupInspect() {
        throw SettingsPanelErrors.panelDisabled("配置备份打包链本部署未建");
    }

    /** POST /api/config-backup/apply：恢复链未建 → 如实拒绝。 */
    @PostMapping("/api/config-backup/apply")
    public Map<String, Object> configBackupApply() {
        throw SettingsPanelErrors.panelDisabled("配置备份打包链本部署未建");
    }
}
