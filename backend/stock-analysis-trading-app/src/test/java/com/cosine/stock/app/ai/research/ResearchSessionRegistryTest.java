package com.cosine.stock.app.ai.research;

import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 研究会话注册表单测（票 M6-04）：事件缓冲游标回放/终态标记/重建竞态防御/
 * 惰性过期清扫（MCP 连接兜底 close）。
 */
class ResearchSessionRegistryTest {

    private static McpClientWrapper wrapper(String name, boolean[] closed) {
        return new McpClientWrapper(name) {
            @Override
            public Mono<Void> initialize() {
                return Mono.empty();
            }

            @Override
            public Mono<List<McpSchema.Tool>> listTools() {
                return Mono.just(List.of());
            }

            @Override
            public Mono<McpSchema.CallToolResult> callTool(String toolName, Map<String, Object> arguments) {
                return Mono.empty();
            }

            @Override
            public Mono<McpSchema.CallToolResult> callTool(String toolName, Map<String, Object> arguments,
                                                           Map<String, Object> meta) {
                return Mono.empty();
            }

            @Override
            public void close() {
                closed[0] = true;
            }
        };
    }

    @Test
    void eventBufferAppendsWithMonotonicIdsAndReplaysFromCursor() {
        ResearchSessionRegistry.SessionEvents events = new ResearchSessionRegistry.SessionEvents();
        assertThat(events.append("text_delta", Map.of("delta", "你"))).isEqualTo(1);
        assertThat(events.append("text_delta", Map.of("delta", "好"))).isEqualTo(2);
        assertThat(events.terminal()).isFalse();
        assertThat(events.append("done", Map.of("total_tokens", 5))).isEqualTo(3);
        assertThat(events.terminal()).isTrue();

        assertThat(events.from(0)).hasSize(3);
        assertThat(events.from(2)).hasSize(1);
        assertThat(events.from(2).get(0).name()).isEqualTo("done");
        assertThat(events.from(99)).isEmpty();
        assertThat(events.from(1).get(0).payload()).containsEntry("delta", "好");
    }

    @Test
    void putIfAbsentReturnsExistingOnRebuildRace() {
        ResearchSessionRegistry registry = new ResearchSessionRegistry();
        ResearchSessionRegistry.SessionRuntime first =
                new ResearchSessionRegistry.SessionRuntime(null, List.of(), "user");
        ResearchSessionRegistry.SessionRuntime second =
                new ResearchSessionRegistry.SessionRuntime(null, List.of(), "system");
        assertThat(registry.putIfAbsent("s1", first)).isSameAs(first);
        assertThat(registry.putIfAbsent("s1", second)).isSameAs(first);
        assertThat(registry.get("s1").keySource()).isEqualTo("user");
    }

    @Test
    void sweepExpiredRemovesIdleRuntimesAndClosesWrappers() throws Exception {
        ResearchSessionRegistry registry = new ResearchSessionRegistry();
        boolean[] closed = new boolean[1];
        McpClientWrapper w = wrapper("fuyao-meta", closed);
        ResearchSessionRegistry.SessionRuntime runtime =
                new ResearchSessionRegistry.SessionRuntime(null, List.of(w), "system");
        registry.putIfAbsent("s2", runtime);

        registry.sweepExpired();
        assertThat(registry.get("s2")).as("TTL 内不清扫").isNotNull();

        runtime.lastUsedAt = System.currentTimeMillis() - ResearchSessionRegistry.TTL_MILLIS - 1_000;
        registry.sweepExpired();
        assertThat(registry.get("s2")).as("超时即惰性清除").isNull();
        assertThat(closed[0]).as("清除时兜底 close MCP 连接").isTrue();
    }

    @Test
    void busyRuntimeSurvivesSweepAndRemoveClosesQuietly() {
        ResearchSessionRegistry registry = new ResearchSessionRegistry();
        boolean[] closed = new boolean[1];
        McpClientWrapper w = wrapper("fuyao-a-share", closed);
        ResearchSessionRegistry.SessionRuntime runtime =
                new ResearchSessionRegistry.SessionRuntime(null, List.of(w), "user");
        runtime.turnRunning.set(true);
        registry.putIfAbsent("s3", runtime);
        runtime.lastUsedAt = System.currentTimeMillis() - ResearchSessionRegistry.TTL_MILLIS - 1_000;

        registry.sweepExpired();
        assertThat(registry.get("s3")).as("轮次进行中的运行时不清扫").isNotNull();

        registry.remove("s3");
        assertThat(registry.get("s3")).isNull();
        assertThat(closed[0]).isTrue();
    }
}
