package com.cosine.stock.app.paper;

import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.channels.FileChannel;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 模拟盘账户持久化（文件账本面，对偶上游 strategy/paper.py 的
 * {@code {data_dir}/paper/accounts/{account_id}/} 布局）：
 *
 * <ul>
 *   <li>布局逐一对偶上游（paper.py:12-16）：{@code account.json} /
 *       {@code orders/order_{id}.json} / {@code fills.jsonl}（append-only
 *       唯一事实源）/{@code positions.json}（物化缓存）/
 *       {@code nav/daily.jsonl} / {@code auto_rules/arule_{id}.json}；</li>
 *   <li><b>用户隔离</b>：上游是单实例全局账本（无用户概念）；本仓多用户，
 *       根路径加 {@code {userId}} 层——
 *       {@code user_data/paper/{userId}/accounts/{accountId}/}（隔离纪律
 *       对齐 V20/V37，spec 关键决定 2）；</li>
 *   <li>account_id 正则 {@code ^[A-Za-z0-9_-]{1,32}$}（paper.py:69,71-75）
 *       + resolve 后必须在根内（fail-closed 逃逸，GuardianProfileStore 同款）；
 *       账户 id 是路由参数、订单/规则 id 是服务端生成——后者同样校验形态；</li>
 *   <li>写串行化：单账户 {@link ReentrantLock}（上游进程级 PAPER_LOCK
 *       paper.py:48-49 的账户级对偶）；append-only 追加在锁内
 *       {@code CREATE|APPEND}；小 JSON 原子写 temp+ATOMIC_MOVE
 *       （上游 fs_utils.atomic_write_text 同语义）；</li>
 *   <li>create_account 幂等（paper.py:170-191 已存在直接返回不覆盖）；
 *       nav 同日幂等重写按日排序（paper.py:1025 _write_nav_line）；</li>
 *   <li>损坏 JSON 一律读为空/跳行并告警——不抛 500、不造数。</li>
 * </ul>
 *
 * <p>delete 的 fail-closed 闸（持仓/挂单非空须 force）在上游 api 层
 * （paper.py:263-288），本仓由 PaperTspController 承担；store 只做整目录
 * wipe（shutil.rmtree 对偶）。
 */
@Component
public class PaperAccountStore {

    private static final Logger log = LoggerFactory.getLogger(PaperAccountStore.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() { };
    /** 上游 paper.py:69 DEFAULT_ACCOUNT_ID / :71-75 校验正则。 */
    public static final String DEFAULT_ACCOUNT_ID = "default";
    public static final Pattern ACCOUNT_ID = Pattern.compile("^[A-Za-z0-9_-]{1,32}$");
    /** 服务端生成的订单/规则 id 形态（order_/arule_ 前缀 + 时间戳 + hex）。 */
    static final Pattern COMPONENT_ID = Pattern.compile("^[A-Za-z0-9_.:-]{1,96}$");

    private final Path root;
    private final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    public PaperAccountStore(DataProperties dataProperties) {
        this.root = Path.of(dataProperties.getDir(), "user_data", "paper");
    }

    // ── 账户 ──

    /**
     * 建账户（幂等，paper.py:170-191）：已存在直接返回现有；新账户
     * {@code status=active}、created_at 北京 ISO。initial_cash 由调用方
     * 校验非正 400 后传入。
     */
    public Map<String, Object> createAccount(long userId, String accountId, String name,
                                             double initialCash, double commissionPct,
                                             double stampTaxPct, double slippageBps,
                                             boolean queueLimitOrders) {
        ReentrantLock lock = lockOf(userId, accountId);
        lock.lock();
        try {
            Optional<Map<String, Object>> existing = readAccount(userId, accountId);
            if (existing.isPresent()) {
                return existing.get();
            }
            Path accountDir = accountDir(userId, accountId);
            if (Files.exists(accountDir.resolve("account.json")) || containsAccountData(accountDir)) {
                throw new IllegalStateException("模拟盘账户文件损坏或残留账本，拒绝覆盖: " + accountId);
            }
            Map<String, Object> account = new LinkedHashMap<>();
            account.put("id", accountId);
            account.put("name", name);
            account.put("initial_cash", initialCash);
            account.put("cash", initialCash);
            account.put("projected_fill_bytes", 0L);
            account.put("commission_pct", commissionPct);
            account.put("stamp_tax_pct", stampTaxPct);
            account.put("slippage_bps", slippageBps);
            account.put("queue_limit_orders", queueLimitOrders);
            account.put("status", "active");
            account.put("created_at", OffsetDateTime.now(BEIJING).toString());
            writeAccount(userId, accountId, account);
            return account;
        } finally {
            lock.unlock();
        }
    }

    public Optional<Map<String, Object>> findAccount(long userId, String accountId) {
        ReentrantLock lock = lockOf(userId, accountId);
        lock.lock();
        try {
            return readAccount(userId, accountId);
        } finally {
            lock.unlock();
        }
    }

    /** 该用户全部账户（list_accounts 对偶，paper.py:198-205）；损坏跳过告警。 */
    public List<Map<String, Object>> listAccounts(long userId) {
        List<Map<String, Object>> out = new ArrayList<>();
        Path accountsRoot = accountsRoot(userId);
        if (!Files.isDirectory(accountsRoot)) {
            return out;
        }
        try (var stream = Files.list(accountsRoot)) {
            for (Path dir : stream.filter(Files::isDirectory).toList()) {
                String accountId = dir.getFileName().toString();
                if (!ACCOUNT_ID.matcher(accountId).matches()) {
                    continue;
                }
                readAccount(userId, accountId).ifPresent(out::add);
            }
        } catch (IOException e) {
            log.warn("paper accounts scan failed: {}",
                    SafeEcho.sanitize(e.toString()));
        }
        out.sort(Comparator.comparing(m -> String.valueOf(m.get("created_at"))));
        return out;
    }

    /** 账户 id 枚举（盘后结算遍历用；无 account.json 的壳目录也算——幂等结算跳过）。 */
    public List<String> listAccountIds(long userId) {
        List<String> out = new ArrayList<>();
        Path accountsRoot = accountsRoot(userId);
        if (!Files.isDirectory(accountsRoot)) {
            return out;
        }
        try (var stream = Files.list(accountsRoot)) {
            for (Path dir : stream.filter(Files::isDirectory).toList()) {
                String accountId = dir.getFileName().toString();
                if (ACCOUNT_ID.matcher(accountId).matches()) {
                    out.add(accountId);
                }
            }
        } catch (IOException e) {
            log.warn("paper account ids scan failed: {}",
                    SafeEcho.sanitize(e.toString()));
        }
        out.sort(String::compareTo);
        return out;
    }

    /** 全部用户 id（路径枚举——盘后结算无请求上下文，user_data/paper/{userId} 一层）。 */
    public List<Long> listUserIds() {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        List<Long> out = new ArrayList<>();
        try (var stream = Files.list(root)) {
            for (Path p : stream.filter(Files::isDirectory).toList()) {
                try {
                    out.add(Long.parseLong(p.getFileName().toString()));
                } catch (NumberFormatException ignored) {
                    // 非数字目录（非用户层）跳过
                }
            }
        } catch (IOException e) {
            log.warn("paper user dirs scan failed: {}",
                    SafeEcho.sanitize(e.toString()));
        }
        Collections.sort(out);
        return out;
    }

    public void saveAccount(long userId, String accountId, Map<String, Object> account) {
        ReentrantLock lock = lockOf(userId, accountId);
        lock.lock();
        try {
            writeAccount(userId, accountId, account);
        } finally {
            lock.unlock();
        }
    }

    /** 整目录 wipe（上游 shutil.rmtree，paper.py:286）；返回账户是否曾存在。 */
    public boolean deleteAccount(long userId, String accountId) {
        ReentrantLock lock = lockOf(userId, accountId);
        lock.lock();
        try {
            Path dir = accountDir(userId, accountId);
            if (!Files.isDirectory(dir)) {
                return false;
            }
            try (var walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException e) {
                        throw new IllegalStateException("删除失败: " + p, e);
                    }
                });
            }
            return true;
        } catch (IOException e) {
            throw new IllegalStateException("模拟盘账户删除失败: " + accountId, e);
        } finally {
            lock.unlock();
        }
    }

    // ── 订单 ──

    public void saveOrder(long userId, String accountId, Map<String, Object> order) {
        String orderId = String.valueOf(order.get("id"));
        requireComponentId(orderId, "订单 id");
        atomicWriteInLock(userId, accountId, Path.of("orders").resolve(orderId + ".json"), order);
    }

    public Optional<Map<String, Object>> findOrder(long userId, String accountId, String orderId) {
        return readJsonInLock(userId, accountId, Path.of("orders").resolve(orderId + ".json"));
    }

    /** 删除订单文件（测试/清局面）；存在返回 true。 */
    public boolean deleteOrder(long userId, String accountId, String orderId) {
        requireComponentId(orderId, "订单 id");
        ReentrantLock lock = lockOf(userId, accountId);
        lock.lock();
        try {
            return Files.deleteIfExists(accountDir(userId, accountId)
                    .resolve("orders").resolve(orderId + ".json"));
        } catch (IOException e) {
            throw new IllegalStateException("订单删除失败: " + orderId, e);
        } finally {
            lock.unlock();
        }
    }

    /** 全部订单，created_at 降序（上游 load_orders+API 排序，paper.py:214-222）。 */
    public List<Map<String, Object>> listOrders(long userId, String accountId) {
        return listDirMaps(userId, accountId, Path.of("orders"), "created_at", false);
    }

    // ── 成交账本（append-only） ──

    /** fills.jsonl 原子追加（上游 append_fill，paper.py:483-487；锁内 CREATE|APPEND）。 */
    public void appendFill(long userId, String accountId, Map<String, Object> fill) {
        ReentrantLock lock = lockOf(userId, accountId);
        lock.lock();
        try {
            Path path = accountDir(userId, accountId).resolve("fills.jsonl");
            Files.createDirectories(path.getParent());
            repairTrailingFillTail(userId, accountId, path);
            Files.writeString(path, JSON.writeValueAsString(fill) + "\n",
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new IllegalStateException("成交账本追加失败", e);
        } finally {
            lock.unlock();
        }
    }

    /** 全量账本按 seq 升序（坏行跳过告警——回放面的容错读）。 */
    public List<Map<String, Object>> loadFills(long userId, String accountId) {
        Path path = accountDir(userId, accountId).resolve("fills.jsonl");
        if (!Files.isRegularFile(path)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    out.add(JSON.readValue(line, MAP));
                } catch (Exception e) {
                    log.warn("paper fill line unreadable, skipped: {}",
                            SafeEcho.sanitize(e.toString()));
                }
            }
        } catch (IOException e) {
            log.warn("paper fills read failed: {}",
                    SafeEcho.sanitize(e.toString()));
        }
        out.sort(Comparator.comparing(m -> ((Number) m.getOrDefault("seq", 0)).longValue()));
        return out;
    }

    public record FillSnapshot(List<Map<String, Object>> fills, long completeBytes) { }

    /** 严格恢复读取：只修剪未被检查点覆盖的半行；完整坏行或已确认字节缺失均失败关闭。 */
    public FillSnapshot loadFillsForRecovery(long userId, String accountId) {
        ReentrantLock lock = lockOf(userId, accountId);
        lock.lock();
        try {
            Path path = accountDir(userId, accountId).resolve("fills.jsonl");
            long checkpoint = readAccount(userId, accountId).map(PaperAccountStore::checkpointOf).orElse(0L);
            if (!Files.isRegularFile(path)) {
                if (checkpoint > 0) {
                    throw new IllegalStateException("模拟盘成交检查点指向缺失台账，拒绝恢复");
                }
                return new FillSnapshot(List.of(), 0);
            }
            byte[] bytes = Files.readAllBytes(path);
            int completeEnd = bytes.length;
            while (completeEnd > 0 && bytes[completeEnd - 1] != '\n') {
                completeEnd--;
            }
            if (checkpoint > completeEnd || checkpoint > 0 && bytes[(int) checkpoint - 1] != '\n') {
                throw new IllegalStateException("模拟盘成交检查点超出完整台账边界或未落在行边界，拒绝恢复");
            }
            if (completeEnd < bytes.length) {
                try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE)) {
                    channel.truncate(completeEnd);
                    channel.force(true);
                }
                log.warn("paper fills truncated incomplete tail: account={} bytes={}", accountId,
                        bytes.length - completeEnd);
            }
            List<Map<String, Object>> fills = new ArrayList<>();
            int start = 0;
            for (int i = 0; i < completeEnd; i++) {
                if (bytes[i] != '\n') {
                    continue;
                }
                String line = new String(bytes, start, i - start, StandardCharsets.UTF_8);
                start = i + 1;
                if (line.isBlank()) {
                    continue;
                }
                try {
                    fills.add(JSON.readValue(line, MAP));
                } catch (Exception e) {
                    throw new IllegalStateException("模拟盘成交账本含完整损坏行，拒绝推进检查点", e);
                }
            }
            fills.sort(Comparator.comparing(m -> ((Number) m.getOrDefault("seq", 0)).longValue()));
            return new FillSnapshot(fills, completeEnd);
        } catch (IOException e) {
            throw new IllegalStateException("模拟盘成交账本恢复读取失败", e);
        } finally {
            lock.unlock();
        }
    }

    /** 账户已有已成交历史证据时，禁止把缺失账本当作新空账户。 */
    public boolean hasRecoveryEvidence(long userId, String accountId, Map<String, Object> account) {
        if (account.get("cash") instanceof Number n
                && Math.abs(n.doubleValue() - PaperLedger.num(account.get("initial_cash"))) > 1e-9) {
            return true;
        }
        if (listOrders(userId, accountId).stream()
                .anyMatch(order -> "filled".equals(String.valueOf(order.get("status"))))) {
            return true;
        }
        return loadPositions(userId, accountId)
                .map(doc -> doc.get("positions") instanceof Map<?, ?> positions
                        && positions.values().stream().anyMatch(position -> position instanceof Map<?, ?> p
                        && PaperLedger.num(p.get("qty")) > 0))
                .orElse(false);
    }

    /** 恢复时判断订单文件是否存在，以区分未导入的旧账记录与损坏订单文件。 */
    public boolean orderFileExists(long userId, String accountId, String orderId) {
        requireComponentId(orderId, "订单 id");
        return Files.isRegularFile(accountDir(userId, accountId)
                .resolve("orders").resolve(orderId + ".json"));
    }

    // ── 持仓物化缓存 ──

    public Optional<Map<String, Object>> loadPositions(long userId, String accountId) {
        return readJsonInLock(userId, accountId, Path.of("positions.json"));
    }

    public void savePositions(long userId, String accountId, Map<String, Object> document) {
        atomicWriteInLock(userId, accountId, Path.of("positions.json"), document);
    }

    // ── NAV 日线 ──

    /** nav/daily.jsonl 全量（paper.py:1035-1041 read_nav）。 */
    public List<Map<String, Object>> loadNav(long userId, String accountId) {
        Path path = accountDir(userId, accountId).resolve("nav").resolve("daily.jsonl");
        if (!Files.isRegularFile(path)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    out.add(JSON.readValue(line, MAP));
                } catch (Exception e) {
                    log.warn("paper nav line unreadable, skipped: {}",
                            SafeEcho.sanitize(e.toString()));
                }
            }
        } catch (IOException e) {
            log.warn("paper nav read failed: {}",
                    SafeEcho.sanitize(e.toString()));
        }
        out.sort(Comparator.comparing(m -> String.valueOf(m.get("date"))));
        return out;
    }

    /**
     * 同日幂等重写（上游 _write_nav_line，paper.py:1025）：同 date 行替换、
     * 按 date 排序后整文件原子重写。
     */
    public void upsertNavLine(long userId, String accountId, Map<String, Object> row) {
        String date = String.valueOf(row.get("date"));
        ReentrantLock lock = lockOf(userId, accountId);
        lock.lock();
        try {
            List<Map<String, Object>> rows = new ArrayList<>(loadNav(userId, accountId));
            rows.removeIf(r -> date.equals(String.valueOf(r.get("date"))));
            rows.add(row);
            rows.sort(Comparator.comparing(m -> String.valueOf(m.get("date"))));
            Path path = accountDir(userId, accountId).resolve("nav").resolve("daily.jsonl");
            Files.createDirectories(path.getParent());
            StringBuilder sb = new StringBuilder();
            for (Map<String, Object> r : rows) {
                sb.append(JSON.writeValueAsString(r)).append('\n');
            }
            Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
            Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new IllegalStateException("NAV 日线落盘失败", e);
        } finally {
            lock.unlock();
        }
    }

    // ── 自动规则 ──

    public void saveAutoRule(long userId, String accountId, Map<String, Object> rule) {
        String ruleId = String.valueOf(rule.get("id"));
        requireComponentId(ruleId, "规则 id");
        atomicWriteInLock(userId, accountId, Path.of("auto_rules").resolve(ruleId + ".json"), rule);
    }

    public Optional<Map<String, Object>> findAutoRule(long userId, String accountId, String ruleId) {
        return readJsonInLock(userId, accountId, Path.of("auto_rules").resolve(ruleId + ".json"));
    }

    public List<Map<String, Object>> listAutoRules(long userId, String accountId) {
        List<Map<String, Object>> all = listDirMaps(userId, accountId, Path.of("auto_rules"), "created_at", true);
        // 上游 glob "arule_*.json"——文件名即规则 id（自带 arule_ 前缀），非前缀文件跳过
        return all.stream().filter(r -> String.valueOf(r.get("id")).startsWith("arule_")).toList();
    }

    public boolean deleteAutoRule(long userId, String accountId, String ruleId) {
        requireComponentId(ruleId, "规则 id");
        ReentrantLock lock = lockOf(userId, accountId);
        lock.lock();
        try {
            return Files.deleteIfExists(accountDir(userId, accountId)
                    .resolve("auto_rules").resolve(ruleId + ".json"));
        } catch (IOException e) {
            throw new IllegalStateException("规则删除失败: " + ruleId, e);
        } finally {
            lock.unlock();
        }
    }

    // ── 内部 ──

    /**
     * 账户级互斥锁（上游进程级 PAPER_LOCK paper.py:48-49 的账户级对偶）：
     * 成交/结算是跨文件读改写（orders + fills + account + positions），
     * 编排层整段持锁；store 各操作可重入同锁。
     */
    public ReentrantLock lockFor(long userId, String accountId) {
        return lockOf(userId, accountId);
    }

    private ReentrantLock lockOf(long userId, String accountId) {
        requireUserId(userId);
        requireAccountId(accountId);
        return locks.computeIfAbsent(userId + "/" + accountId, k -> new ReentrantLock());
    }

    private Path accountsRoot(long userId) {
        requireUserId(userId);
        return root.resolve(String.valueOf(userId)).resolve("accounts");
    }

    private Path accountDir(long userId, String accountId) {
        requireUserId(userId);
        requireAccountId(accountId);
        Path path = accountsRoot(userId).resolve(accountId).normalize();
        if (!path.startsWith(root.normalize())) {
            throw new IllegalArgumentException("账户 id 越界: " + accountId);
        }
        return path;
    }

    private Optional<Map<String, Object>> readAccount(long userId, String accountId) {
        Path path = accountDir(userId, accountId).resolve("account.json");
        if (!Files.isRegularFile(path)) {
            return Optional.empty();
        }
        try {
            Map<String, Object> value = JSON.readValue(Files.readString(path, StandardCharsets.UTF_8), MAP);
            String status = String.valueOf(value.get("status"));
            if (!"active".equals(status) && !"frozen".equals(status)
                    || !accountId.equals(value.get("id"))
                    || !finiteNumber(value.get("initial_cash"), 0)
                    || !finiteNumber(value.get("cash"), 0)
                    || !finiteNumber(value.get("commission_pct"), 0)
                    || !finiteNumber(value.get("stamp_tax_pct"), 0)
                    || !finiteNumber(value.get("slippage_bps"), 0)
                    || !(value.get("queue_limit_orders") instanceof Boolean)
                    || !(value.get("created_at") instanceof String createdAt) || createdAt.isBlank()) {
                log.warn("paper account has invalid fields, ignored: {}", accountId);
                return Optional.empty();
            }
            checkpointOf(value);   // absent checkpoint is legacy; malformed checkpoint is not
            return Optional.of(value);
        } catch (Exception e) {
            log.warn("paper account unreadable: {} {}",
                    accountId, SafeEcho.sanitize(e.toString()));
            return Optional.empty();
        }
    }

    private void writeAccount(long userId, String accountId, Map<String, Object> account) {
        try {
            Path dir = accountDir(userId, accountId);
            Files.createDirectories(dir);
            atomicWrite(dir.resolve("account.json"), account);
        } catch (IOException e) {
            throw new IllegalStateException("模拟盘账户落盘失败", e);
        }
    }

    /** 锁内原子写（相对 accountDir 的相对路径）。 */
    private void atomicWriteInLock(long userId, String accountId, Path relative, Map<String, Object> value) {
        ReentrantLock lock = lockOf(userId, accountId);
        lock.lock();
        try {
            Path path = accountDir(userId, accountId).resolve(relative).normalize();
            if (!path.startsWith(accountDir(userId, accountId).normalize())) {
                throw new IllegalArgumentException("路径越界: " + relative);
            }
            Files.createDirectories(path.getParent());
            atomicWrite(path, value);
        } catch (IOException e) {
            throw new IllegalStateException("模拟盘文件落盘失败: " + relative, e);
        } finally {
            lock.unlock();
        }
    }

    private Optional<Map<String, Object>> readJsonInLock(long userId, String accountId, Path relative) {
        ReentrantLock lock = lockOf(userId, accountId);
        lock.lock();
        try {
            Path path = accountDir(userId, accountId).resolve(relative).normalize();
            if (!path.startsWith(accountDir(userId, accountId).normalize()) || !Files.isRegularFile(path)) {
                return Optional.empty();
            }
            return Optional.of(JSON.readValue(Files.readString(path, StandardCharsets.UTF_8), MAP));
        } catch (Exception e) {
            log.warn("paper file unreadable: {} {}",
                    relative, SafeEcho.sanitize(e.toString()));
            return Optional.empty();
        } finally {
            lock.unlock();
        }
    }

    /** 目录内全部 JSON（orders/ 或 auto_rules/），按排序键升/降序；损坏跳过。 */
    private List<Map<String, Object>> listDirMaps(long userId, String accountId,
                                                  Path relative, String sortKey, boolean ascending) {
        ReentrantLock lock = lockOf(userId, accountId);
        lock.lock();
        try {
            Path dir = accountDir(userId, accountId).resolve(relative).normalize();
            List<Map<String, Object>> out = new ArrayList<>();
            if (!Files.isDirectory(dir)) {
                return out;
            }
            try (var stream = Files.list(dir)) {
                for (Path p : stream.filter(f -> f.getFileName().toString().endsWith(".json")).toList()) {
                    try {
                        out.add(JSON.readValue(Files.readString(p, StandardCharsets.UTF_8), MAP));
                    } catch (Exception e) {
                        log.warn("paper file unreadable, skipped: {}",
                                SafeEcho.sanitize(e.toString()));
                    }
                }
            } catch (IOException e) {
                log.warn("paper dir scan failed: {}",
                        SafeEcho.sanitize(e.toString()));
            }
            out.sort(ascending
                    ? Comparator.comparing(m -> String.valueOf(m.get(sortKey)))
                    : Comparator.comparing((Map<String, Object> m) -> String.valueOf(m.get(sortKey))).reversed());
            return out;
        } finally {
            lock.unlock();
        }
    }

    private void repairTrailingFillTail(long userId, String accountId, Path path) throws IOException {
        if (!Files.isRegularFile(path)) {
            return;
        }
        byte[] bytes = Files.readAllBytes(path);
        if (bytes.length == 0 || bytes[bytes.length - 1] == '\n') {
            return;
        }
        int boundary = bytes.length - 1;
        while (boundary >= 0 && bytes[boundary] != '\n') {
            boundary--;
        }
        long completeBytes = boundary + 1L;
        long checkpoint = readAccount(userId, accountId).map(PaperAccountStore::checkpointOf).orElse(0L);
        if (checkpoint > completeBytes) {
            throw new IllegalStateException("模拟盘成交检查点覆盖半行台账，拒绝追加");
        }
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE)) {
            channel.truncate(completeBytes);
            channel.force(true);
        }
        log.warn("paper fills incomplete tail isolated before append: account={} bytes={}",
                accountId, bytes.length - completeBytes);
    }

    private static boolean finiteNumber(Object value, double minimum) {
        return value instanceof Number n && Double.isFinite(n.doubleValue())
                && n.doubleValue() >= minimum;
    }

    private static boolean containsAccountData(Path accountDir) {
        return Files.exists(accountDir.resolve("fills.jsonl"))
                || Files.exists(accountDir.resolve("positions.json"))
                || Files.exists(accountDir.resolve("orders"))
                || Files.exists(accountDir.resolve("nav"))
                || Files.exists(accountDir.resolve("auto_rules"));
    }

    private static long checkpointOf(Map<String, Object> account) {
        Object value = account.get("projected_fill_bytes");
        if (value == null) {
            return 0L;
        }
        if (!(value instanceof Number n) || !Double.isFinite(n.doubleValue())
                || n.longValue() < 0 || n.doubleValue() != n.longValue()) {
            throw new IllegalStateException("模拟盘成交检查点无效，拒绝文件操作");
        }
        return n.longValue();
    }

    private void atomicWrite(Path path, Map<String, Object> value) throws IOException {
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        Files.writeString(tmp, JSON.writeValueAsString(value), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void requireUserId(long userId) {
        if (userId <= 0) {
            throw new IllegalArgumentException("非法用户: " + userId);
        }
    }

    private static void requireAccountId(String accountId) {
        if (accountId == null || !ACCOUNT_ID.matcher(accountId).matches()) {
            throw new IllegalArgumentException("非法账户 id: " + accountId);
        }
    }

    private static void requireComponentId(String id, String label) {
        if (id == null || !COMPONENT_ID.matcher(id).matches()) {
            throw new IllegalArgumentException("非法" + label + ": " + id);
        }
    }
}
