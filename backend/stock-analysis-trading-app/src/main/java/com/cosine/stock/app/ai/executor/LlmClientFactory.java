package com.cosine.stock.app.ai.executor;

import io.agentscope.extensions.model.openai.OpenAIChatModel;
import org.springframework.stereotype.Component;

/**
 * LLM 客户端工厂（票16 AC6，ADR-0005 每请求工厂）：
 * 按解析出的用户配置每请求构建 {@link OpenAIChatModel}，
 * 规避 AgentScope「单实例同一时刻只允许一个 call()」的并发限制；
 * 不持有任何共享可变状态——实例只随请求存活，密钥不缓存。
 */
@Component
public class LlmClientFactory {

    /** 每次调用返回全新实例（stream=false：非流式补全路径）。 */
    public OpenAIChatModel create(LlmResolveQryExe.ResolvedLlm resolved) {
        return OpenAIChatModel.builder()
                .baseUrl(resolved.baseUrl())
                .apiKey(resolved.apiKey() == null ? "" : resolved.apiKey())
                .modelName(resolved.modelName())
                .stream(false)
                .build();
    }
}
