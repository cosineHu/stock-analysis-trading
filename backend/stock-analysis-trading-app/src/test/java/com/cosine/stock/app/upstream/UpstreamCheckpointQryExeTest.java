package com.cosine.stock.app.upstream;

import java.time.Clock;
import com.cosine.stock.infrastructure.upstream.PortTraceReader;
import com.cosine.stock.infrastructure.upstream.UpstreamLockReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 上游 checkpoint 聚合单测（票 M7-01）：FakeGitRunner（repo 关键字路由响应表）
 * 全分支——synced/behind/unknown、agentscope tag 比较、tsp behind_count、TTL
 * 缓存命中不重查、refresh 失效、全 unknown degraded、lock 缺失 degraded。
 * 文件走 @TempDir 现写（reader 每轮现读语义的真实消费）。
 */
class UpstreamCheckpointQryExeTest {

    /** 按查询内容关键字路由响应（包含匹配，先到先得）；无命中 → null（模拟离线）。 */
    static final class FakeGit implements GitRunner {
        final AtomicInteger calls = new AtomicInteger();
        final Map<String, String> routes;

        FakeGit(Map<String, String> routes) {
            this.routes = new LinkedHashMap<>(routes);
        }

        @Override
        public String run(List<String> gitArgs) {
            calls.incrementAndGet();
            String query = String.join(" ", gitArgs);
            for (Map.Entry<String, String> route : routes.entrySet()) {
                if (query.contains(route.getKey())) {
                    return route.getValue();
                }
            }
            return null;
        }
    }

    private static final String LOCK = """
            sidecars:
              vibe-trading:
                repo: https://github.com/HKUDS/Vibe-Trading
                pinned_commit: 5c2766f9eca2aaaa
                integration: [mcp://vibe-trading-mcp]
            frameworks:
              tick-stock-panel:
                repo: https://github.com/shy3130/tick-stock-panel
                pinned_commit: e9359c4fa77ebbbb
                cadence: 每 checkpoint
              agentscope-java:
                repo: https://github.com/agentscope-ai/agentscope-java
                version: 2.0.2
                tag_commit: 6070cb6ce2decccc
                cadence: 月度
            """;
    private static final String TRACE = """
            traces:
              - java_class: FuyaoClient
                upstream:
                  repo: financial-api
                  path: src/api/
                baseline_commit: 765513c26160dddd
                status: ported
                milestone: M1
                notes: 契约快照基线
            """;

    private UpstreamCheckpointQryExe newExe(Path docsDir, GitRunner git, long ttlSeconds) {
        return new UpstreamCheckpointQryExe(
                new UpstreamLockReader(docsDir), new PortTraceReader(docsDir), git, ttlSeconds,
                Clock.systemUTC());
    }

    private Path writeLock(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("upstream-lock.yaml"), LOCK);
        Files.writeString(dir.resolve("port-trace.yaml"), TRACE);
        return dir;
    }

    @Test
    void statesFollowHeadPrefixAndTagMatch(@TempDir Path dir) throws Exception {
        writeLock(dir);
        GitRunner git = new FakeGit(Map.of(
                "HKUDS/Vibe-Trading", "5c2766f9eca2aaaadeadbeef\tHEAD",
                "tick-stock-panel", "ffffffffffffaaaa\tHEAD",
                "agentscope-java", "abc\trefs/tags/v2.0.2"));
        UpstreamCheckpointQryExe.CheckpointsView view = newExe(dir, git, 600).get();
        assertThat(view.sources()).hasSize(3);
        assertThat(view.sources().get(0).state()).isEqualTo("synced");
        assertThat(view.sources().get(1).state()).isEqualTo("behind");
        assertThat(view.sources().get(2).state()).isEqualTo("synced");
        assertThat(view.degraded()).isFalse();
        assertThat(view.note()).isNull();
    }

    @Test
    void agentscopeBehindCarriesLatestTagAndUnknownWhenOffline(@TempDir Path dir) throws Exception {
        writeLock(dir);
        GitRunner git = new FakeGit(Map.of(
                "tick-stock-panel", "e9359c4fa77ebbbbffff\tHEAD",
                "agentscope-java", "abc\trefs/tags/v2.0.3"));
        UpstreamCheckpointQryExe.CheckpointsView view = newExe(dir, git, 600).get();
        assertThat(view.sources().get(0).state()).isEqualTo("unknown");
        UpstreamCheckpointQryExe.SourceView agentscope = view.sources().get(2);
        assertThat(agentscope.state()).isEqualTo("behind");
        assertThat(agentscope.latestTag()).isEqualTo("2.0.3");
        assertThat(view.degraded()).as("behind 不算全 unknown").isFalse();
    }

    @Test
    void tspBehindCountConsumesRevList(@TempDir Path dir) throws Exception {
        writeLock(dir);
        GitRunner git = new FakeGit(Map.of(
                "rev-list --count", "7",
                "tick-stock-panel", "ffffffffffffaaaa\tHEAD",
                "agentscope-java", "abc\trefs/tags/v2.0.2",
                "HKUDS/Vibe-Trading", "5c2766f9eca2aaaa\tHEAD"));
        UpstreamCheckpointQryExe.CheckpointsView view = newExe(dir, git, 600).get();
        UpstreamCheckpointQryExe.SourceView tsp = view.sources().get(1);
        assertThat(tsp.behindCount()).isEqualTo(7);
        assertThat(tsp.state()).isEqualTo("behind");
    }

    @Test
    void allUnknownDegradesWithNote(@TempDir Path dir) throws Exception {
        writeLock(dir);
        UpstreamCheckpointQryExe.CheckpointsView view = newExe(dir, gitArgs -> null, 600).get();
        assertThat(view.degraded()).isTrue();
        assertThat(view.note()).contains("scripts/upstream-sync --fetch");
        assertThat(view.sources()).allSatisfy(s -> assertThat(s.state()).isEqualTo("unknown"));
    }

    @Test
    void missingLockDegradesWithEmptySources(@TempDir Path dir) {
        UpstreamCheckpointQryExe.CheckpointsView view = newExe(dir.resolve("nope"),
                gitArgs -> null, 600).get();
        assertThat(view.degraded()).isTrue();
        assertThat(view.sources()).isEmpty();
        assertThat(view.note()).contains("上游 lock 不可读");
    }

    @Test
    void traceStaticFaceMapsContractKeys(@TempDir Path dir) throws Exception {
        writeLock(dir);
        GitRunner git = new FakeGit(Map.of(
                "HKUDS/Vibe-Trading", "5c2766f9eca2aaaa\tHEAD",
                "tick-stock-panel", "e9359c4fa77ebbbb\tHEAD",
                "agentscope-java", "abc\trefs/tags/v2.0.2"));
        UpstreamCheckpointQryExe.CheckpointsView view = newExe(dir, git, 600).get();
        assertThat(view.traces()).hasSize(1);
        UpstreamCheckpointQryExe.TraceView trace = view.traces().get(0);
        assertThat(trace.javaClass()).isEqualTo("FuyaoClient");
        assertThat(trace.baseline()).isEqualTo("765513c26160");
        assertThat(trace.paths()).isEqualTo("src/api/");
        assertThat(trace.notes()).isEqualTo("契约快照基线");
    }

    @Test
    void ttlCacheHitsAndRefreshInvalidates(@TempDir Path dir) throws Exception {
        writeLock(dir);
        FakeGit git = new FakeGit(new LinkedHashMap<>(Map.of(
                "tick-stock-panel", "e9359c4fa77ebbbbffff\tHEAD",
                "agentscope-java", "abc\trefs/tags/v2.0.2",
                "HKUDS/Vibe-Trading", "5c2766f9eca2aaaa\tHEAD")));
        UpstreamCheckpointQryExe exe = newExe(dir, git, 600);
        exe.get();
        int callsAfterFirst = git.calls.get();
        exe.get();
        exe.get();
        assertThat(git.calls.get()).as("TTL 内重复查询命中缓存").isEqualTo(callsAfterFirst);
        // 换响应表后 refresh → 状态随新数据变化
        git.routes.put("HKUDS/Vibe-Trading", "ffffffffffff\tHEAD");
        UpstreamCheckpointQryExe.CheckpointsView refreshed = exe.refresh();
        assertThat(refreshed.sources().get(0).state()).isEqualTo("behind");
        assertThat(git.calls.get()).as("refresh 强失效后重建").isGreaterThan(callsAfterFirst);
    }
}
