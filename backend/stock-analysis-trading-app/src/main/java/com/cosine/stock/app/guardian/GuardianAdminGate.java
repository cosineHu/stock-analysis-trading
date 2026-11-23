package com.cosine.stock.app.guardian;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.exception.GuardianErrors;
import com.cosine.stock.infrastructure.storage.user.UserRepository;

import org.springframework.stereotype.Component;

/**
 * 守护全局池写面归属校验（M107：清偿 checkpoint 补记一百五十六挂账的 P2
 * 「多用户运营前须产品决策归属校验」）。
 *
 * <p><b>为什么必须是写面门而不是 per-user 隔离</b>：守护档案池
 * {@code user_data/strategy_guardian/{strategy_id}.json} 的键是
 * <b>策略 id</b>，而策略目录（26 内建 + composite 组合）是全局共享的——
 * 同一策略只能有一份档案，per-user 子目录会与上游
 * {@code services/guardian_store.py} 的文件面语义分叉（上游是单用户桌面，
 * 档案池天然全局单份）。既能消除多用户脚枪、又不改动文件面与上游对偶的
 * 最小决策就是：<b>池子的变更权归 ADMIN</b>。
 *
 * <p>写面清单（{@code GuardianTspController} 调用本闸门）：
 * adopt / drop / rerun / run / combinations/{scan,create} / config PATCH。
 * 读面（overview / runs / run detail / SSE / config GET / lab report）保持
 * 「登录即可」：它们是共享分析态（同 {@code /api/ai/reports} 公共只读面
 * 口径），且 run 本身已按 userId 隔离（GUARDIAN-NF 404 谓词）。
 *
 * <p><b>不设门的写路径</b>（有意保留，见 javadoc）：挖掘发布旁路
 * {@code GuardianMiningGateExe.onPublished}——挖掘是普通用户功能，发布成功
 * 即建立 mining_gate 基线是票09 的系统行为（幂等、不覆盖历史）；该路径写入
 * 池的是「这条已发布策略的发布事实」，而后续 drop/rerun 仍须 ADMIN。
 * 单用户部署（当前唯一形态）下 ADMIN 与功能用户同体，无感知差异。
 */
@Component
public class GuardianAdminGate {

    private final UserContextResolver users;
    private final UserRepository userRepository;

    public GuardianAdminGate(UserContextResolver users, UserRepository userRepository) {
        this.users = users;
        this.userRepository = userRepository;
    }

    /**
     * 当前用户须为 ACTIVE ADMIN，否则 403 GUARDIAN-403（注册表登记）。
     * 判定单点复用 {@link UserRepository#isAdminMember}（与 EVT-403/KNOW-403
     * 同族，避免三处各抄一份 status 过滤）。
     */
    public void requireAdmin() {
        long userId = users.currentUserId();
        if (!userRepository.isAdminMember(userId)) {
            throw new BizException(GuardianErrors.FORBIDDEN,
                    "策略守护档案为全局共享池，仅 ADMIN 可修改（adopt/drop/rerun/run/组合/config）");
        }
    }
}