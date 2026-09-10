package com.cosine.stock.app.upstream;

import java.util.List;

/**
 * 只读 git 命令缝（M7 upstream 域，spec Q1/Q6）：upstream checkpoint 面对上游
 * drift 的唯一出站通道。参数表<b>不含</b> {@code git} 可执行文件本身
 * （{@code ["ls-remote", <repo-url>, "HEAD"]} 形态）。
 *
 * <p><b>为什么 web 端只做只读命令、不做 fetch/同步</b>：fetch/subtree pull 会改写
 * 工作树与 remote-tracking 引用，属本地变更动作——同步归
 * {@code scripts/upstream-sync --fetch} 与每周 upstream-check Action；web 面只
 * 消费已 fetch 的 remote-tracking ref（tsp behind_count）与公网 ls-remote。
 *
 * <p>失败语义：非零退出 / 超时（单命令 {@code app.upstream.git-timeout-seconds}，
 * 缺省 5s）/ IO 异常 / 命令不在只读白名单 → 返回 {@code null}（不抛），
 * 由调用方把对应上游降级为 {@code state=unknown}（spec Q6）。
 */
public interface GitRunner {

    /**
     * 执行只读 git 命令，返回 stdout（已 trim）；按上面失败语义返回 null。
     *
     * @param gitArgs git 子命令与参数（不含 "git" 本身）
     * @return stdout trim 后文本；失败为 null
     */
    String run(List<String> gitArgs);
}
