package com.cosine.stock.adapter.web.workbench;

import com.alibaba.cola.dto.SingleResponse;
import com.cosine.stock.app.ai.executor.AiPingQryExe;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * AI 运行时冒烟端点（票04）：登录后 POST /ai/ping 完成一次真实 LLM 一问一答。
 */
@RestController
@RequestMapping("/ai")
public class AiController {

    private final AiPingQryExe aiPingQryExe;

    public AiController(AiPingQryExe aiPingQryExe) {
        this.aiPingQryExe = aiPingQryExe;
    }

    @PostMapping("/ping")
    public SingleResponse<Map<String, String>> ping(@RequestBody(required = false) Map<String, String> body) {
        String message = body == null ? null : body.get("message");
        String answer = aiPingQryExe.execute(message);
        return SingleResponse.of(Map.of("reply", answer));
    }
}
