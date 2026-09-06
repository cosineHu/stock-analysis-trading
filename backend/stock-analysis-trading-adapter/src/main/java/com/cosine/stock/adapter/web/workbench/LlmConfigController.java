package com.cosine.stock.adapter.web.workbench;

import com.alibaba.cola.dto.SingleResponse;
import com.cosine.stock.app.ai.executor.LlmConfigCmdExe;
import com.cosine.stock.app.ai.executor.LlmResolveQryExe;
import com.cosine.stock.app.ai.executor.LlmTestExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.dto.LlmConfigCmd;
import com.cosine.stock.client.dto.LlmConfigVO;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 设置中心之模型配置（票16）：/api/settings/llm CRUD + 单配置连通性测试。
 * api_key 只收明文（写入 user_secrets）、只回掩码；测试结果失败以 ok=false 表达。
 */
@RestController
@RequestMapping("/api/settings/llm")
public class LlmConfigController {

    private final LlmConfigCmdExe llmConfigCmdExe;
    private final LlmTestExe llmTestExe;
    private final UserContextResolver userContextResolver;

    public LlmConfigController(LlmConfigCmdExe llmConfigCmdExe,
                               LlmTestExe llmTestExe,
                               UserContextResolver userContextResolver) {
        this.llmConfigCmdExe = llmConfigCmdExe;
        this.llmTestExe = llmTestExe;
        this.userContextResolver = userContextResolver;
    }

    @PostMapping
    public SingleResponse<LlmConfigVO> create(@RequestBody LlmConfigCmd cmd) {
        return SingleResponse.of(llmConfigCmdExe.create(userContextResolver.currentUserId(), cmd));
    }

    @GetMapping("/list")
    public SingleResponse<List<LlmConfigVO>> list() {
        return SingleResponse.of(llmConfigCmdExe.list(userContextResolver.currentUserId()));
    }

    @PutMapping("/{id}")
    public SingleResponse<LlmConfigVO> update(@PathVariable long id, @RequestBody LlmConfigCmd cmd) {
        return SingleResponse.of(llmConfigCmdExe.update(userContextResolver.currentUserId(), id, cmd));
    }

    @DeleteMapping("/{id}")
    public SingleResponse<Void> delete(@PathVariable long id) {
        llmConfigCmdExe.delete(userContextResolver.currentUserId(), id);
        return SingleResponse.of(null);
    }

    @PostMapping("/{id}/test")
    public SingleResponse<LlmTestExe.TestResult> test(@PathVariable long id) {
        return SingleResponse.of(llmTestExe.test(userContextResolver.currentUserId(), id));
    }
}
