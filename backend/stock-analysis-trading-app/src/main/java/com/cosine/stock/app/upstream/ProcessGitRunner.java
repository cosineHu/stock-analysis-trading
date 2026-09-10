package com.cosine.stock.app.upstream;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * {@link GitRunner} 默认实现：本机 git 子进程，<b>只读白名单</b>。
 *
 * <p>白名单（命令参数构造前校验，违规直接返回 null 不起进程，spec Q1）：
 * <ul>
 *   <li>{@code ls-remote [url] [ref]}（可携 {@code --tags} {@code --refs}）——
 *       查上游 HEAD/tags，走公网，不碰工作树；</li>
 *   <li>{@code rev-list --count <range>}——本地 remote-tracking ref 计数
 *       （tsp subtree behind_count，消费已 fetch 的 {@code tsp/main}）。</li>
 * </ul>
 * 其余子命令/旗标（fetch、push、checkout、{@code --upload-pack=} 之类）一律拒绝。
 * ProcessBuilder 直传参数数组不经 shell，无注入面；白名单是纵深防御
 * （URL 来自受版本管理的 lock.yaml，仍不让任意 git 子命令可执行）。
 *
 * <p>失败语义（spec Q6）：非零退出 / 超时（单命令
 * {@code app.upstream.git-timeout-seconds}，缺省 5，超时 destroyForcibly）/
 * IO 异常（git 不在 PATH）→ null，调用方降级该上游为 unknown。
 * git 可执行文件取 PATH 上的 {@code git}；rev-list 以 JVM 工作目录定位仓库
 * （dev 运行 cwd=backend/，在仓内）。
 */
@Component
public class ProcessGitRunner implements GitRunner {

    /** 只读白名单子命令。 */
    private static final Set<String> ALLOWED_SUBCOMMANDS = Set.of("ls-remote", "rev-list");

    /** 只读白名单旗标（rev-list 须带 --count；ls-remote 允许 --tags/--refs）。 */
    private static final Set<String> ALLOWED_FLAGS = Set.of("--count", "--tags", "--refs");

    private final Duration timeout;

    @Autowired
    public ProcessGitRunner(@Value("${app.upstream.git-timeout-seconds:5}") long timeoutSeconds) {
        this(Duration.ofSeconds(timeoutSeconds));
    }

    /** 测试直注形态（不经 Spring 属性解析）。 */
    public ProcessGitRunner(Duration timeout) {
        this.timeout = timeout;
    }

    @Override
    public String run(List<String> gitArgs) {
        if (!whitelisted(gitArgs)) {
            return null;
        }
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(gitArgs);
        try {
            Process process = new ProcessBuilder(cmd).start();
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return null;
            }
            if (process.exitValue() != 0) {
                return null;
            }
            // 白名单命令 stdout 量级很小（单行 hash/计数/短 tag 清单），进程退出后一次读尽
            return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return null;
        }
    }

    /** 白名单校验：子命令 + 旗标收口 + 必须有非旗标操作数（URL/range）。包内可见供单测。 */
    static boolean whitelisted(List<String> gitArgs) {
        if (gitArgs == null || gitArgs.isEmpty()) {
            return false;
        }
        String sub = gitArgs.get(0);
        if (!ALLOWED_SUBCOMMANDS.contains(sub)) {
            return false;
        }
        if ("rev-list".equals(sub) && !gitArgs.contains("--count")) {
            return false;   // rev-list 只开放计数形态
        }
        boolean sawOperand = false;
        for (String arg : gitArgs.subList(1, gitArgs.size())) {
            if (arg == null || arg.isBlank()) {
                return false;
            }
            if (arg.startsWith("-")) {
                if (!ALLOWED_FLAGS.contains(arg)) {
                    return false;
                }
            } else {
                sawOperand = true;
            }
        }
        return sawOperand;
    }
}
