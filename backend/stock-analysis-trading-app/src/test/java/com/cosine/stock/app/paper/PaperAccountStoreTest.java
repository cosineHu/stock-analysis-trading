package com.cosine.stock.app.paper;

import com.cosine.stock.infrastructure.config.DataProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 文件账本面锚（票01）：幂等建户 / 路径逃逸拒绝 / fills 追加回放顺序 /
 * nav 同日幂等 / 损坏降级 / 用户隔离。
 */
class PaperAccountStoreTest {

    @TempDir
    Path dir;

    private PaperAccountStore store() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        return new PaperAccountStore(props);
    }

    private static Map<String, Object> fill(long seq, String date, String side, int qty, double price) {
        Map<String, Object> fill = new LinkedHashMap<>();
        fill.put("seq", seq);
        fill.put("ts", "2026-03-02T15:00:00+08:00");
        fill.put("date", date);
        fill.put("order_id", "order_x");
        fill.put("symbol", "600519.SH");
        fill.put("asset_type", "stock");
        fill.put("side", side);
        fill.put("qty", qty);
        fill.put("price", price);
        fill.put("fee", 5.0);
        fill.put("kind", "fill");
        return fill;
    }

    @Test
    void createAccountIsIdempotent() {
        PaperAccountStore store = store();
        Map<String, Object> first = store.createAccount(7, "default", "主账户",
                1_000_000.0, 0.00025, 0.001, 5.0, false);
        assertThat(first.get("status")).isEqualTo("active");
        assertThat(first.get("cash")).isEqualTo(1_000_000.0);
        // 第二次创建不覆盖（同 id 原样返回）
        Map<String, Object> second = store.createAccount(7, "default", "改了名",
                2_000_000.0, 0.001, 0.002, 10.0, true);
        assertThat(second.get("cash")).isEqualTo(1_000_000.0);
        assertThat(second.get("name")).isEqualTo("主账户");
        assertThat(second.get("queue_limit_orders")).isEqualTo(false);
        assertThat(store.listAccounts(7)).hasSize(1);
    }

    @Test
    void createAccountRefusesToOverwriteCorruptAccountOrOrphanedLedger() throws Exception {
        PaperAccountStore store = store();
        store.createAccount(7, "broken", null, 1.0, 0, 0, 0, false);
        Path dirPath = dir.resolve("user_data/paper/7/accounts/broken");
        Files.writeString(dirPath.resolve("account.json"), "{broken");

        assertThatThrownBy(() -> store.createAccount(7, "broken", null, 2.0, 0, 0, 0, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("拒绝覆盖");
        assertThat(Files.readString(dirPath.resolve("account.json"))).isEqualTo("{broken");

        Path orphan = dir.resolve("user_data/paper/7/accounts/orphan");
        Files.createDirectories(orphan);
        Files.writeString(orphan.resolve("fills.jsonl"), "legacy-ledger");
        assertThatThrownBy(() -> store.createAccount(7, "orphan", null, 2.0, 0, 0, 0, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("拒绝覆盖");
        assertThat(Files.readString(orphan.resolve("fills.jsonl"))).isEqualTo("legacy-ledger");

        Path navOnly = dir.resolve("user_data/paper/7/accounts/nav_only/nav");
        Files.createDirectories(navOnly);
        Files.writeString(navOnly.resolve("daily.jsonl"), "legacy-nav");
        assertThatThrownBy(() -> store.createAccount(7, "nav_only", null, 2.0, 0, 0, 0, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("拒绝覆盖");

        Path rulesOnly = dir.resolve("user_data/paper/7/accounts/rules_only/auto_rules");
        Files.createDirectories(rulesOnly);
        Files.writeString(rulesOnly.resolve("arule_old.json"), "legacy-rule");
        assertThatThrownBy(() -> store.createAccount(7, "rules_only", null, 2.0, 0, 0, 0, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("拒绝覆盖");
    }

    @Test
    void accountWithMissingRequiredFieldsIsRejectedAndCannotBeRecreated() throws Exception {
        PaperAccountStore store = store();
        Path accountDir = dir.resolve("user_data/paper/7/accounts/default");
        Files.createDirectories(accountDir);
        Path accountFile = accountDir.resolve("account.json");
        Files.writeString(accountFile, "{\"status\":\"active\"}");

        assertThat(store.findAccount(7, "default")).isEmpty();
        assertThatThrownBy(() -> store.createAccount(7, "default", null, 5_000.0, 0, 0, 0, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("拒绝覆盖");
        assertThat(Files.readString(accountFile)).isEqualTo("{\"status\":\"active\"}");
    }

    @Test
    void accountIdValidationAndEscape() {
        PaperAccountStore store = store();
        assertThatThrownBy(() -> store.findAccount(7, "../x"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("非法账户 id");
        assertThatThrownBy(() -> store.findAccount(7, "a".repeat(33)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.createAccount(0, "default", null, 1, 0, 0, 0, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("非法用户");
    }

    @Test
    void fillsAppendInSeqOrderAndNavIsIdempotentPerDay() {
        PaperAccountStore store = store();
        store.createAccount(7, "default", null, 1_000_000.0, 0, 0, 0, false);
        store.appendFill(7, "default", fill(2, "2026-03-02", "buy", 100, 10.0));
        store.appendFill(7, "default", fill(1, "2026-03-02", "buy", 100, 9.0));
        // loadFills 按 seq 升序（回放权威顺序）；JSON 往返后 Number 形态按 long 比较
        List<Map<String, Object>> fills = store.loadFills(7, "default");
        assertThat(fills).hasSize(2);
        assertThat(((Number) fills.get(0).get("seq")).longValue()).isEqualTo(1L);
        assertThat(((Number) fills.get(1).get("seq")).longValue()).isEqualTo(2L);

        store.upsertNavLine(7, "default", Map.of("date", "2026-03-02", "cash", 999.0, "mv", 1.0, "nav", 1000.0));
        store.upsertNavLine(7, "default", Map.of("date", "2026-03-01", "cash", 500.0, "mv", 0.0, "nav", 500.0));
        store.upsertNavLine(7, "default", Map.of("date", "2026-03-02", "cash", 998.0, "mv", 2.0, "nav", 1000.0));
        List<Map<String, Object>> nav = store.loadNav(7, "default");
        assertThat(nav).hasSize(2);   // 同日行被替换不叠加
        assertThat(nav.get(0).get("date")).isEqualTo("2026-03-01");
        assertThat(nav.get(1).get("date")).isEqualTo("2026-03-02");
        assertThat(nav.get(1).get("cash")).isEqualTo(998.0);
    }

    @Test
    void incompleteTailIsIsolatedBeforeNextAppend() throws Exception {
        PaperAccountStore store = store();
        store.createAccount(7, "default", null, 1_000_000.0, 0, 0, 0, false);
        store.appendFill(7, "default", fill(1, "2026-03-02", "buy", 100, 10.0));
        Path fills = dir.resolve("user_data/paper/7/accounts/default/fills.jsonl");
        Files.writeString(fills, "{truncated", java.nio.file.StandardOpenOption.APPEND);

        store.appendFill(7, "default", fill(2, "2026-03-03", "buy", 100, 11.0));

        assertThat(store.loadFills(7, "default")).hasSize(2);
        assertThat(Files.readString(fills)).endsWith("\n").doesNotContain("truncated");
    }

    @Test
    void recoveryReaderRejectsCompleteCorruptionAndPreservesCheckpoint() throws Exception {
        PaperAccountStore store = store();
        store.createAccount(7, "default", null, 1_000_000.0, 0, 0, 0, false);
        Path fills = dir.resolve("user_data/paper/7/accounts/default/fills.jsonl");
        Files.createDirectories(fills.getParent());
        Files.writeString(fills, "{broken}\n");

        assertThatThrownBy(() -> store.loadFillsForRecovery(7, "default"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("完整损坏行");
        assertThat(((Number) store.findAccount(7, "default").orElseThrow()
                .get("projected_fill_bytes")).longValue()).isZero();
    }

    @Test
    void ordersCrudSortedByCreatedAtDesc() {
        PaperAccountStore store = store();
        store.createAccount(7, "default", null, 1_000_000.0, 0, 0, 0, false);
        store.saveOrder(7, "default", Map.of("id", "order_a", "created_at", "2026-03-02T10:00:00+08:00", "status", "pending"));
        store.saveOrder(7, "default", Map.of("id", "order_b", "created_at", "2026-03-02T11:00:00+08:00", "status", "filled"));
        store.saveOrder(7, "default", Map.of("id", "order_c", "created_at", "2026-03-01T09:00:00+08:00", "status", "pending"));
        List<Map<String, Object>> orders = store.listOrders(7, "default");
        assertThat(orders.stream().map(o -> o.get("id"))).containsExactly("order_b", "order_a", "order_c");
        assertThat(store.findOrder(7, "default", "order_a")).isPresent();
        // 读面路径逃逸 fail-closed：不抛不泄——读为空（订单不存在语义，cancel → 400）
        assertThat(store.findOrder(7, "default", "../escape")).isEmpty();
    }

    @Test
    void corruptFilesDegradeAndDeleteWipes() throws Exception {
        PaperAccountStore store = store();
        store.createAccount(7, "default", null, 1.0, 0, 0, 0, false);
        // 账户文件损坏 → 读为空（不抛 500）
        Files.writeString(dir.resolve("user_data/paper/7/accounts/default/account.json"), "{broken");
        assertThat(store.findAccount(7, "default")).isEmpty();
        assertThat(store.listAccounts(7)).isEmpty();

        // delete 全目录 wipe
        store.createAccount(7, "tmp", null, 1.0, 0, 0, 0, false);
        store.saveOrder(7, "tmp", Map.of("id", "order_t", "created_at", "t", "status", "pending"));
        assertThat(store.deleteAccount(7, "tmp")).isTrue();
        assertThat(store.listAccountIds(7)).containsExactly("default");
        assertThat(store.deleteAccount(7, "tmp")).isFalse();
    }

    @Test
    void sameAccountIdIsolatedPerUser() {
        PaperAccountStore store = store();
        store.createAccount(7, "default", "u7", 1_000_000.0, 0, 0, 0, false);
        store.createAccount(8, "default", "u8", 2_000_000.0, 0, 0, 0, false);
        assertThat(store.findAccount(7, "default").orElseThrow().get("cash")).isEqualTo(1_000_000.0);
        assertThat(store.findAccount(8, "default").orElseThrow().get("cash")).isEqualTo(2_000_000.0);
        assertThat(store.listUserIds()).containsExactly(7L, 8L);
    }
}
