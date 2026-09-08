package com.cosine.stock.app.monitor;

import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.exception.LotErrors;
import com.cosine.stock.domain.monitor.Lots;
import com.cosine.stock.infrastructure.storage.monitor.LotRepository;
import com.cosine.stock.infrastructure.storage.monitor.LotRepository.LotRow;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * lots CRUD 用例（票 M3-08，api-contract §2.7 lots 端点族后端）。语义逐条
 * 镜像 TSP app/api/lots.py + strategy/lots.py（port-trace 同票登记）：
 *
 * <ul>
 *   <li><b>校验序</b> = normalize（补缺省 + symbol canonical 归一 + 服务端字段
 *       剥离）→ validate（fail-closed 400，domain {@link Lots}）；</li>
 *   <li><b>upsert 语义</b>（TSP lotSave 同）：POST 无 id（或空白）→ 新建
 *       （BIGSERIAL 服务端生成，TSP 客户端生成 id 的服务端化）；带数字 id →
 *       更新本人既有批次（created_at 保留建行值）；id 指向不存在/他人批次 →
 *       400 LOT-001（工单契约未知 id 400，偏离 TSP 文件存储无此分支）；</li>
 *   <li><b>per-user 上限</b>（app.monitor.max-lots-per-user，默认 50）：仅新建
 *       计数（更新不占额度），超限 400 LOT-007——引擎每轮全量扫描的负载上界
 *       护栏（§9.5 同款防风暴打底）；</li>
 *   <li><b>联动即时生效</b>：引擎每轮从 lots 表现读激活批次派生虚拟规则
 *       （{@link Lots#priceRule}/{@link Lots#dateRule}，不进 monitor_rules 表、
 *       无缓存）——本用例只写 lots 表，增删改后下一轮评估即反映；</li>
 *   <li><b>用户隔离</b>：全部读写经 {@link UserContextResolver} 收敛，SQL 谓词
 *       携带 user_id；DELETE 未知/他人 id 一律 400 LOT-001（工单契约）。</li>
 * </ul>
 */
@Component
public class LotExe {

    private final LotRepository repository;
    private final UserContextResolver userContext;
    private final int maxLotsPerUser;

    public LotExe(LotRepository repository,
                  UserContextResolver userContext,
                  @Value("${app.monitor.max-lots-per-user:" + Lots.DEFAULT_MAX_LOTS_PER_USER + "}")
                  int maxLotsPerUser) {
        this.repository = repository;
        this.userContext = userContext;
        this.maxLotsPerUser = Math.max(1, maxLotsPerUser);
    }

    /** GET /api/lots：本人批次集（id 升序 = TSP 列表序）。 */
    public List<Map<String, Object>> list() {
        long userId = userContext.currentUserId();
        return repository.lots(userId).stream().map(LotExe::shape).toList();
    }

    /**
     * POST /api/lots：建/改（upsert），返回规范化后的 Lot 契约形状
     * （{ok, lot} 的 lot 位；id 契约 string）。
     */
    public Map<String, Object> save(Map<String, Object> input) {
        Map<String, Object> lot = Lots.normalize(input);
        Lots.validate(lot);
        long userId = userContext.currentUserId();
        Long id = parseId(lot.get("id"));
        if (id != null) {
            // 带 id 更新：须为本人既有批次（TSP lotSave 编辑分支；未知/他人 → 400）
            if (repository.lot(userId, id).isEmpty()) {
                throw LotErrors.lotNotFound(String.valueOf(id));
            }
        } else if (repository.count(userId) >= maxLotsPerUser) {
            // 上限仅新建计数（upsert 更新不占额度，MonitorRuleExe 同语义）
            throw LotErrors.limitExceeded(maxLotsPerUser);
        }
        long savedId = persist(userId, id, lot);
        return shape(repository.lot(userId, savedId).orElseThrow());
    }

    /** DELETE /api/lots/{id}：删除本人批次；未知/他人 id → 400 LOT-001。 */
    public void delete(String idRaw) {
        long userId = userContext.currentUserId();
        Long id = parseId(idRaw);
        if (repository.delete(userId, id) == 0) {
            throw LotErrors.lotNotFound(String.valueOf(idRaw));
        }
    }

    // ------------------------------------------------------------ 内部

    /** 落库：id null → insert（RETURNING 生成 id）；否则 update（created_at 保留）。 */
    private long persist(long userId, Long id, Map<String, Object> lot) {
        String symbol = text(lot.get("symbol"));
        BigDecimal qty = decimal(lot.get("qty"));
        BigDecimal costPrice = decimal(lot.get("cost_price"));
        BigDecimal targetPct = decimal(lot.get("target_pct"));
        BigDecimal stopPct = decimal(lot.get("stop_pct"));
        if (id == null) {
            return repository.insert(userId, symbol, qty, costPrice,
                    parseDate(lot.get("buy_date")), targetPct, stopPct,
                    parseDate(lot.get("remind_date")), (int) doubleOf(lot.get("lead_days")));
        }
        repository.update(userId, id, symbol, qty, costPrice,
                parseDate(lot.get("buy_date")), targetPct, stopPct,
                parseDate(lot.get("remind_date")), (int) doubleOf(lot.get("lead_days")));
        return id;
    }

    /** Lot 契约出参形状（§2.7 interface Lot；id string、日期 ISO、created_at ISO 秒）。 */
    static Map<String, Object> shape(LotRow row) {
        Map<String, Object> lot = new LinkedHashMap<>();
        lot.put("id", String.valueOf(row.id()));
        lot.put("symbol", row.symbol());
        lot.put("qty", row.qty());
        lot.put("cost_price", row.costPrice());
        lot.put("buy_date", row.buyDate() == null ? null : row.buyDate().toString());
        lot.put("target_pct", row.targetPct());
        lot.put("stop_pct", row.stopPct());
        lot.put("remind_date", row.remindDate() == null ? null : row.remindDate().toString());
        lot.put("lead_days", row.leadDays());
        lot.put("created_at", row.createdAt().truncatedTo(ChronoUnit.SECONDS).toString());
        return lot;
    }

    /** id 解析：null/空白 → null（新建）；数字串 → Long；其余 400 LOT-002。 */
    private static Long parseId(Object raw) {
        String id = raw == null ? "" : String.valueOf(raw).trim();
        if (id.isEmpty()) {
            return null;
        }
        if (!id.chars().allMatch(Character::isDigit)) {
            throw LotErrors.idInvalid(id);
        }
        try {
            return Long.parseLong(id);
        } catch (NumberFormatException e) {
            throw LotErrors.idInvalid(id);
        }
    }

    /** Number → BigDecimal（保留十进制表示；validate 已保证为有限数字）。 */
    private static BigDecimal decimal(Object raw) {
        if (raw instanceof BigDecimal b) {
            return b;
        }
        return new BigDecimal(String.valueOf(doubleOf(raw)));
    }

    private static double doubleOf(Object raw) {
        return raw instanceof Number n ? n.doubleValue() : 0;
    }

    private static LocalDate parseDate(Object raw) {
        String text = text(raw);
        return text.isEmpty() ? null : java.time.LocalDate.parse(text);
    }

    private static String text(Object raw) {
        return raw == null ? "" : String.valueOf(raw).trim();
    }
}
