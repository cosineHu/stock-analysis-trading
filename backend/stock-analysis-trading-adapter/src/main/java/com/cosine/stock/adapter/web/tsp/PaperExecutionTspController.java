package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.PaperErrors;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 模拟盘执行通道（custom/paper-execution）具名拒绝（票06；spec 偏差登记
 * 第 1 条）。上游是 1151 行的 L2 扩展：冻结回测配置快照（sha256 revision
 * 指纹）→ 绑定独立 paper 账户 → 每 15s tick 用策略引擎当日信号驱动下单 +
 * 实时风控（service.py 678 行）。本仓缺三块数据/执行面：
 *
 * <ol>
 *   <li>策略信号 tick 执行器（engine.run 当日信号扇出）；</li>
 *   <li>冻结快照指纹（definition_revision / dependency sha256 校验）；</li>
 *   <li>实时风控（protective risk / 预开盘卖单重提）。</li>
 * </ol>
 *
 * <p>按零造数纪律不做半对实现：全部形状统一 400 PAPER-EXEC-501 具名拒绝
 * （前端 executionClient 本就 catch 降级显示，行为安全）；替代路径 =
 * paper 自动跟单规则（本控制器同轮真做）或回测。所有 5 形状与上游
 * routes.py:108-157 同路径同方法挂载——前端探测脚本不再计缺口。
 */
@RestController
@RequestMapping("/api/custom/paper-execution")
public class PaperExecutionTspController {

    private static BizException reject() {
        return new BizException(PaperErrors.EXEC_UNSUPPORTED,
                "模拟盘执行通道未建：缺策略信号 tick 执行器/冻结快照指纹/实时风控"
                        + "（替代路径：paper 自动跟单规则或回测）");
    }

    @GetMapping("/bindings")
    public Map<String, Object> bindings() {
        throw reject();
    }

    @GetMapping("/state")
    public Map<String, Object> state(@RequestParam(defaultValue = "default") String account) {
        throw reject();
    }

    @PostMapping("/preview")
    public Map<String, Object> preview(@RequestBody(required = false) Map<String, Object> body,
                                       @RequestParam(defaultValue = "default") String account) {
        throw reject();
    }

    @PutMapping("/binding")
    public Map<String, Object> bind(@RequestBody(required = false) Map<String, Object> body,
                                    @RequestParam(defaultValue = "default") String account) {
        throw reject();
    }

    @PostMapping("/enabled")
    public Map<String, Object> enabled(@RequestBody(required = false) Map<String, Object> body,
                                       @RequestParam(defaultValue = "default") String account) {
        throw reject();
    }
}
