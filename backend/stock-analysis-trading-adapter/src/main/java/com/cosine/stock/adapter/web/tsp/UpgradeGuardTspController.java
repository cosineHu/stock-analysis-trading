package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 升级保护守卫（TSP {@code app/api/upgrade_guard.py} 对偶，4 端点）。
 *
 * <p><b>本仓的真实状态是「未启用」</b>，而且这个答案是诚实的：上游这套机制依赖
 * 发行包携带的版本清单（{@code manifest.json}）+ 程序目录，用来在二次开发者改动
 * 程序文件后自动归档其版本，避免升级时丢失。本仓从源码构建、由 Git 管理改动，
 * 没有「程序目录 + 发行清单」这个前提，机制无从运行。
 *
 * <p>前端对此有完整分支：{@code st?.enabled === false} 时显示
 * 「当前安装未携带版本清单（源码运行）— 请使用 Git 管理二次开发改动，配合
 * scripts/upgrade_check.py 做升级预检」。所以 {@code GET /status} 回
 * {@code enabled:false} 是**如实投影**，不是敷衍。
 *
 * <p>三个动作端点（scan / restore / dismiss）在未启用语义下都没有对象可操作，
 * 统一回 400 + 原因；回 ok 会让用户以为真的扫描/恢复了。
 */
@RestController
@RequestMapping("/api/upgrade-guard")
public class UpgradeGuardTspController {

    private static final String NOT_APPLICABLE =
            "本部署从源码构建、由 Git 管理改动，无发行包版本清单与程序目录，升级保护机制不适用";

    /**
     * GET /api/upgrade-guard/status：如实回 {@code enabled:false} + 原因。
     *
     * <p>不回 {@code enabled:true} 空清单——那会让卡片展开一堆「扫描/恢复」按钮，
     * 点了全是错误。
     */
    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("enabled", false);
        body.put("reason", NOT_APPLICABLE);
        body.put("scanning", false);
        body.put("pending_report", null);
        body.put("modified", List.of());
        body.put("added", List.of());
        return body;
    }

    @PostMapping("/scan")
    public Map<String, Object> scan() {
        throw new BizException("UPGRADE-GUARD-501", NOT_APPLICABLE + "，无程序目录可扫描");
    }

    @PostMapping("/restore")
    public Map<String, Object> restore() {
        throw new BizException("UPGRADE-GUARD-501", NOT_APPLICABLE + "，无归档可恢复");
    }

    @PostMapping("/dismiss-report")
    public Map<String, Object> dismissReport() {
        throw new BizException("UPGRADE-GUARD-501", NOT_APPLICABLE + "，无待确认报告");
    }
}
