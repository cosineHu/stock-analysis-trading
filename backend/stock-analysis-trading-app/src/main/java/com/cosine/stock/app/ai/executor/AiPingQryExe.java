package com.cosine.stock.app.ai.executor;

import com.alibaba.cola.exception.BizException;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * LLM 连通性冒烟（票04 /ai/ping）：一次最小一问一答。
 * key/base-url 未配置时返回引导错误（不抛堆栈）；
 * Model bean 由 agentscope openai starter 按 agentscope.* 属性装配。
 */
@Component
public class AiPingQryExe {

    static final String AI_NOT_CONFIGURED = "AI-101";

    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(30);

    private final ObjectProvider<Model> modelProvider;
    private final String configuredApiKey;

    public AiPingQryExe(ObjectProvider<Model> modelProvider,
                        @Value("${AI_API_KEY:}") String envApiKey) {
        this.modelProvider = modelProvider;
        // 直读 env 而非 agentscope.openai.api-key 属性：约定 key 只经 AI_API_KEY 注入
        //（见 scripts/configure-ai.sh）；若未来允许属性直配，此处需同步改读取来源。
        this.configuredApiKey = envApiKey == null ? "" : envApiKey.trim();
    }

    public String execute(String message) {
        String question = (message == null || message.isBlank()) ? "ping" : message.trim();

        Model model = modelProvider.getIfAvailable();
        if (model == null || configuredApiKey.isEmpty()) {
            throw new BizException(AI_NOT_CONFIGURED,
                    "LLM 未配置：请设置环境变量 AI_API_KEY（及可选 AI_BASE_URL / AI_MODEL_NAME）后重启。"
                            + "本地可用 scripts/configure-ai.sh 交互配置（票04）。");
        }

        Msg userMsg = new UserMessage(question);
        List<ChatResponse> responses = model
                .stream(List.of(userMsg), null, null)
                .collectList()
                .block(CALL_TIMEOUT);

        StringBuilder answer = new StringBuilder();
        if (responses != null) {
            for (ChatResponse response : responses) {
                if (response.getContent() == null) {
                    continue;
                }
                response.getContent().stream()
                        .filter(block -> block instanceof TextBlock)
                        .map(block -> ((TextBlock) block).getText())
                        .filter(text -> text != null && !text.isEmpty())
                        .forEach(answer::append);
            }
        }
        if (answer.isEmpty()) {
            throw new BizException("AI-102", "LLM 返回空响应（检查 AI_BASE_URL 端点与模型名）");
        }
        return answer.toString();
    }
}
