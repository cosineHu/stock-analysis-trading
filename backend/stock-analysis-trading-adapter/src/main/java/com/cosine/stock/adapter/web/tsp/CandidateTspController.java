package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.factor.CandidateExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 研究候选 CRUD（票 M4-07，api-contract §2.8 candidates 节；TSP api/backtest.py
 * candidates_list/candidate_create/candidate_update/candidate_delete 同形状）：
 * GET → {items: ResearchCandidate[]}、POST → ResearchCandidate、PATCH →
 * ResearchCandidate、DELETE → {ok}。promote/publish 升格动作归 M4.5（spec
 * Further Notes 裁量——与挖掘运行时一体，M4 不提供端点）。
 *
 * <p>user_id 隔离：列表/单条读写全部当前登录用户域（跨用户 id 不可见不可改）。
 */
@RestController
@RequestMapping("/api/backtest/candidates")
public class CandidateTspController {

    private final CandidateExe exe;
    private final UserContextResolver users;

    public CandidateTspController(CandidateExe exe, UserContextResolver users) {
        this.exe = exe;
        this.users = users;
    }

    @GetMapping
    public Map<String, Object> list() {
        List<Map<String, Object>> items = exe.list(users.currentUserId());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        return body;
    }

    @PostMapping
    public Object create(@RequestBody Map<String, Object> body) {
        try {
            return ResponseEntity.ok(exe.create(users.currentUserId(),
                    body.get("kind"), body.get("name"), body.get("source_id"),
                    mapOf(body.get("config")), mapOf(body.get("metrics")),
                    body.get("data_as_of"), body.get("status")));
        } catch (CandidateExe.CandidateException e) {
            return CandidateTspController.error(e.status(), e.getMessage());
        }
    }

    @PatchMapping("/{candidateId}")
    public Object update(@PathVariable String candidateId, @RequestBody Map<String, Object> body) {
        try {
            return ResponseEntity.ok(exe.update(users.currentUserId(), candidateId,
                    body.get("name"), body.get("status")));
        } catch (CandidateExe.CandidateException e) {
            return error(e.status(), e.getMessage());
        }
    }

    @DeleteMapping("/{candidateId}")
    public Object delete(@PathVariable String candidateId) {
        try {
            exe.delete(users.currentUserId(), candidateId);
            return Map.of("ok", true);
        } catch (CandidateExe.CandidateException e) {
            return error(e.status(), e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }

    private static ResponseEntity<Map<String, Object>> error(int status, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("detail", message);
        body.put("message", message);
        return ResponseEntity.status(status).body(body);
    }
}
