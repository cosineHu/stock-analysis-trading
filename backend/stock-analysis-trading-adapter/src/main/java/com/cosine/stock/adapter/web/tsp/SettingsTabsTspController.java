package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.client.exception.SettingsPanelErrors;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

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

    /** PUT /api/settings/preferences/nav-order：导航顺序为静态投影，无偏好存储 →
     *  如实拒绝（SETTINGS-AI-001「不支持界面覆写」同语义，非 404 噪音）。 */
    @PutMapping("/api/settings/preferences/nav-order")
    public Map<String, Object> saveNavOrder() {
        throw SettingsPanelErrors.panelDisabled("本部署导航为固定投影，不支持界面覆写 nav-order");
    }

    /** PUT /api/settings/preferences/nav-hidden：同上。 */
    @PutMapping("/api/settings/preferences/nav-hidden")
    public Map<String, Object> saveNavHidden() {
        throw SettingsPanelErrors.panelDisabled("本部署导航为固定投影，不支持界面覆写 nav-hidden");
    }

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
