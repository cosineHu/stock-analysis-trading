package com.cosine.stock.app.paper;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.PaperErrors;
import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 执行通道状态文件（票01；对偶上游 custom/paper_execution/service.py 状态面
 * :34-97 + :322-335）：
 *
 * <ul>
 *   <li>布局 {@code {data}/user_data/extensions/paper_execution/{accountId}.json}
 *       （routes lifespan 建目录；账户 id 校验同 PaperAccountStore——防逃逸）；</li>
 *   <li>字段 v1 逐字：{@code version/account/snapshot/revision/enabled/status/
 *       message/bound_at/last_bar/events/risk/exits/checked_at/risk_message}
 *       （differences 仅读取时注入不落盘，上游 :71 同）；</li>
 *   <li>加载校验（:37-59）：版本≠1 / 账户不符 / snapshot 非 dict / digest
 *       不符 / enabled 非 bool → 域异常（「跟单状态版本或内容不可用」族文案）；
 *       缺省 enabled=false、status=paused（缺字段不复活旧信号）；</li>
 *   <li>事件 newest-first cap 100（:322-335）；原子写 temp+ATOMIC_MOVE；</li>
 *   <li>损坏/新版文件不执行：读为占位行（bindings 面）+ get 抛 409。</li>
 * </ul>
 */
@Component
public class PaperExecutionStore {

    private static final Logger log = LoggerFactory.getLogger(PaperExecutionStore.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() { };
    public static final int STATE_VERSION = 1;
    public static final int MAX_EVENTS = 100;
    public static final String DIR_NAME = "paper_execution";

    private final Path root;
    private final ReentrantLock lock = new ReentrantLock();

    public PaperExecutionStore(DataProperties dataProperties) {
        this.root = Path.of(dataProperties.getDir(), "user_data", "extensions", DIR_NAME);
    }

    /** 读绑定状态；文件缺失 → empty；损坏/校验不过 → 域异常（get → 409）。 */
    public Optional<Map<String, Object>> load(long userId, String accountId) {
        Path path = pathOf(userId, accountId);
        if (!Files.isRegularFile(path)) {
            return Optional.empty();
        }
        lock.lock();
        try {
            Map<String, Object> state;
            try {
                state = JSON.readValue(Files.readString(path, StandardCharsets.UTF_8), MAP);
            } catch (Exception e) {
                throw domainError("跟单状态不可读，已停止执行；请重新绑定该账户");
            }
            validateState(state, accountId);
            return Optional.of(state);
        } finally {
            lock.unlock();
        }
    }

    /** list 面：损坏文件出占位行（上游 :88-97 同语义），不抛。根 = {userId}/ 子层。 */
    public List<Map<String, Object>> listAll(long userId) {
        List<Map<String, Object>> out = new ArrayList<>();
        Path userRoot = root.resolve(String.valueOf(userId));
        if (!Files.isDirectory(userRoot)) {
            return out;
        }
        List<Path> files;
        try (var stream = Files.list(userRoot)) {
            files = stream.filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
        } catch (IOException e) {
            log.warn("paper-execution bindings scan failed: {}",
                    SafeEcho.sanitize(e.toString()));
            return out;
        }
        for (Path p : files) {
            String accountId = p.getFileName().toString().replace(".json", "");
            try {
                Map<String, Object> state = JSON.readValue(Files.readString(p, StandardCharsets.UTF_8), MAP);
                validateState(state, accountId);
                out.add(state);
            } catch (Exception e) {
                Map<String, Object> placeholder = new LinkedHashMap<>();
                placeholder.put("account", accountId);
                placeholder.put("name", "策略快照不可读");
                placeholder.put("enabled", false);
                placeholder.put("status", "blocked");
                placeholder.put("message", "请检查扩展数据后重新绑定");
                out.add(placeholder);
            }
        }
        return out;
    }

    /** 全部用户 id（tick 遍历面——无请求上下文，与 PaperAccountStore 同纪律）。 */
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
                    // 非用户层目录跳过
                }
            }
        } catch (IOException e) {
            log.warn("paper-execution user dirs scan failed: {}",
                    SafeEcho.sanitize(e.toString()));
        }
        Collections.sort(out);
        return out;
    }

    public void save(long userId, String accountId, Map<String, Object> state) {
        lock.lock();
        try {
            Path path = pathOf(userId, accountId);
            Files.createDirectories(path.getParent());
            atomicWrite(path, state);
        } catch (IOException e) {
            throw domainError("扩展数据无法保存，请检查数据目录");
        } finally {
            lock.unlock();
        }
    }

    /** 事件追加（newest-first，cap 100；上游 _event :322-335）。 */
    @SuppressWarnings("unchecked")
    public void appendEvent(long userId, String accountId, Map<String, Object> state,
                            String symbol, String side, String reason, String message,
                            String orderId) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("at", PaperRules.cnNowIso());
        event.put("symbol", symbol);
        event.put("side", side);
        event.put("reason", reason);
        event.put("message", message);
        event.put("order_id", orderId);
        List<Object> events = new ArrayList<>();
        if (state.get("events") instanceof List<?> existing) {
            events.addAll(existing);
        }
        events.add(0, event);
        while (events.size() > MAX_EVENTS) {
            events.remove(events.size() - 1);
        }
        state.put("events", events);
    }

    /** 校验规则（上游 _load :37-59 逐条；可选字段缺省保守）。 */
    @SuppressWarnings("unchecked")
    private void validateState(Map<String, Object> state, String accountId) {
        boolean versionOk = state.get("version") instanceof Number n && n.intValue() == STATE_VERSION;
        if (!versionOk) {
            throw domainError("跟单状态版本或内容不可用，已停止执行；请检查扩展数据");
        }
        if (!accountId.equals(String.valueOf(state.get("account")))) {
            throw domainError("跟单状态版本或内容不可用，已停止执行；请检查扩展数据");
        }
        if (!(state.get("snapshot") instanceof Map)) {
            throw domainError("跟单状态版本或内容不可用，已停止执行；请检查扩展数据");
        }
        Object revision = state.get("revision");
        if (!(revision instanceof String r) || r.length() != 64) {
            throw domainError("跟单参数快照校验失败，已停止执行");
        }
        if (!PaperExecutionSnapshotExe.digest(state.get("snapshot")).equals(r)) {
            throw domainError("跟单参数快照校验失败，已停止执行");
        }
        if (!(state.get("enabled") instanceof Boolean)) {
            state.put("enabled", false);
        }
        if (!(state.get("status") instanceof String)) {
            state.put("status", "paused");
        }
        if (!(state.get("message") instanceof String)) {
            state.put("message", "请核对参数后恢复跟单");
        }
        state.putIfAbsent("events", new ArrayList<>());
        state.putIfAbsent("risk", new LinkedHashMap<>());
        state.putIfAbsent("exits", new LinkedHashMap<>());
        state.putIfAbsent("last_bar", null);
    }

    private Path pathOf(long userId, String accountId) {
        if (userId <= 0) {
            throw domainError("非法用户");
        }
        if (accountId == null || !PaperAccountStore.ACCOUNT_ID.matcher(accountId).matches()) {
            throw domainError("账户 ID 非法 (仅限字母数字下划线短横线, ≤32 字符): " + accountId);
        }
        Path path = root.resolve(String.valueOf(userId)).resolve(accountId + ".json").normalize();
        if (!path.startsWith(root.normalize())) {
            throw domainError("账户 ID 非法: " + accountId);
        }
        return path;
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

    /** 执行通道域错误（上游 ValueError → 409 同语义；ErrorHttpStatus 登记 409）。 */
    public static BizException domainError(String message) {
        return new BizException(
                PaperErrors.EXEC_CONFLICT, message);
    }
}
