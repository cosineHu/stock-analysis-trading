package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.monitor.LotExe;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * TSP 兼容 lots 端点族（票 M3-08，ADR-0006 原生 JSON、无 COLA 包装；
 * 语义逐条镜像 TSP app/api/lots.py，port-trace 同票登记）。路径/形状保持
 * TSP 蛇形；响应形状见 docs/api-contract §2.7：
 * <pre>
 * GET    /api/lots        → {lots: Lot[]}（仅本人，id 升序）
 * POST   /api/lots        体 Lot → {ok, lot}（upsert：无 id 新建 / 带数字 id 更新；
 *                          校验失败 400 LOT-0xx）
 * DELETE /api/lots/{id}   → {ok:true}（未知/他人 id 400 LOT-001，工单契约）
 * </pre>
 *
 * <p>请求体以原始 Map 透传（Lot 全形状经 app 层 normalize/validate 后落库；
 * created_at 服务端字段被剥离，其余未知键不落库——persist 只读已知键）。鉴权走
 * 统一 Spring Security 会话链（未登录 401）；
 * 数据按当前登录用户隔离。提醒联动不在此面：引擎每轮从 lots 表现读
 * （LotExe javadoc 声明），保存/删除后下一轮评估即时生效。
 */
@RestController
@RequestMapping("/api/lots")
public class LotTspController {

    private final LotExe lotExe;

    public LotTspController(LotExe lotExe) {
        this.lotExe = lotExe;
    }

    @GetMapping
    public Map<String, Object> list() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("lots", lotExe.list());
        return body;
    }

    @PostMapping
    public Map<String, Object> save(@RequestBody Map<String, Object> lot) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("lot", lotExe.save(lot));
        return body;
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        lotExe.delete(id);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        return body;
    }
}
