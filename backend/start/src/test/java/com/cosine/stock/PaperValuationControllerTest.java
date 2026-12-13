package com.cosine.stock;

import com.cosine.stock.adapter.web.tsp.PaperTspController;
import com.cosine.stock.app.paper.PaperAccountStore;
import com.cosine.stock.app.paper.PaperAutoRuleExe;
import com.cosine.stock.app.paper.PaperLedger;
import com.cosine.stock.app.paper.PaperMarketData;
import com.cosine.stock.app.paper.PaperOrderExe;
import com.cosine.stock.app.paper.PaperRules;
import com.cosine.stock.app.realtime.executor.SnapshotCache;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.domain.market.SnapshotQuote;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Direct controller calls only: no Spring context, Docker, parquet or filesystem. */
class PaperValuationControllerTest {
    private static final long USER = 7L;
    private static final String A = "600000.SH";
    private static final String B = "510300.SH";
    private static final Map<String, Double> RAW = Map.of(A, 12.0, B, 25.0);

    private PaperAccountStore store;
    private PaperLedger ledger;
    private PaperMarketData market;
    private SnapshotCache snapshots;
    private PaperAutoRuleExe autoRules;
    private PaperTspController controller;

    @BeforeEach
    void setUp() {
        UserContextResolver users = mock(UserContextResolver.class);
        store = mock(PaperAccountStore.class);
        ledger = mock(PaperLedger.class);
        market = mock(PaperMarketData.class);
        snapshots = mock(SnapshotCache.class);
        autoRules = mock(PaperAutoRuleExe.class);
        controller = new PaperTspController(users, store, mock(PaperOrderExe.class), ledger,
                autoRules, market, snapshots);
        when(autoRules.listRules(eq(USER), anyString(), anyBoolean())).thenReturn(List.of());
        when(users.currentUserId()).thenReturn(USER);
        when(ledger.overview(eq(USER), anyString(), anyMap(), anyBoolean())).thenAnswer(invocation -> {
            Map<String, Double> prices = invocation.getArgument(2);
            boolean estimating = invocation.getArgument(3);
            // A costs 10, B costs 20; raw close is deliberately different from both.
            double a = prices.getOrDefault(A, 10.0);
            double b = prices.getOrDefault(B, 20.0);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("initialized", true);
            result.put("cash", 100.0);
            result.put("market_value", 100 * a + 200 * b);
            result.put("total", 100 + 100 * a + 200 * b);
            result.put("total_pnl", 100 * (a - 10) + 200 * (b - 20));
            result.put("estimating", estimating);
            result.put("holdings", List.of(Map.of("symbol", A, "last_price", a),
                    Map.of("symbol", B, "last_price", b)));
            return result;
        });
    }

    @Test
    void overviewUsesLatestRawCloseRatherThanCostWithoutLive() {
        account("default", "active");
        when(ledger.latestDisplayPrices(USER, "default")).thenReturn(RAW);

        var overview = controller.overview("default");

        assertThat(overview).containsEntry("total", 6300.0).containsEntry("estimating", false);
        assertPrices(overview, 12.0, 25.0);
        verify(ledger).overview(USER, "default", RAW, false);
        verifyNoInteractions(market);
    }

    @Test
    void positionsUsesRawCloseAndNeverReadsLiveSnapshot() {
        when(ledger.latestDisplayPrices(USER, "default")).thenReturn(RAW);

        var positions = controller.positions("default");

        assertThat(positions).containsEntry("initialized", true).containsOnlyKeys("holdings", "initialized");
        assertPrices(positions, 12.0, 25.0);
        verify(ledger).overview(USER, "default", RAW, false);
        verifyNoInteractions(snapshots, market);
    }

    @Test
    void overviewPartialLiveOverlayKeepsUncoveredRawClose() {
        account("default", "active");
        when(ledger.latestDisplayPrices(USER, "default")).thenReturn(RAW);
        snapshot(quote(A, 15.0, today()));

        var overview = controller.overview("default");

        assertThat(overview).containsEntry("total", 6600.0).containsEntry("estimating", true);
        assertPrices(overview, 15.0, 25.0);
        verify(ledger).overview(USER, "default", Map.of(A, 15.0, B, 25.0), true);
        assertThat(RAW).containsExactlyInAnyOrderEntriesOf(Map.of(A, 12.0, B, 25.0));
    }

    @Test
    void unrelatedLiveQuoteDoesNotMarkOverviewOrCompareAsEstimating() {
        var active = account("default", "active");
        when(store.listAccounts(USER)).thenReturn(List.of(active));
        when(ledger.latestDisplayPrices(USER, "default")).thenReturn(RAW);
        when(ledger.latestDisplayPrices(USER, List.of("default"))).thenReturn(RAW);
        snapshot(quote("000001.SZ", 15.0, today()));

        var overview = controller.overview("default");
        var comparison = rows(controller.compare()).get(0);

        assertThat(overview).containsEntry("estimating", false).containsEntry("total", 6300.0);
        assertThat(comparison).containsEntry("estimating", false).containsEntry("live_total", null)
                .containsEntry("total", 6300.0);
        verify(ledger, never()).overview(eq(USER), anyString(), anyMap(), eq(true));
    }

    @Test
    void frozenOverviewKeepsRawCloseAndDoesNotReadLive() {
        account("default", "frozen");
        when(ledger.latestDisplayPrices(USER, "default")).thenReturn(RAW);

        var overview = controller.overview("default");

        assertThat(overview).containsEntry("total", 6300.0).containsEntry("estimating", false);
        verify(ledger, never()).overview(eq(USER), anyString(), anyMap(), eq(true));
        verifyNoInteractions(snapshots);
    }

    @Test
    void compareBatchesAllAccountIdsOnceAndPreservesBaselineUnderPartialLive() {
        var active = account("active", "active");
        var frozen = account("frozen", "frozen");
        when(store.listAccounts(USER)).thenReturn(List.of(active, frozen));
        when(ledger.latestDisplayPrices(USER, List.of("active", "frozen"))).thenReturn(RAW);
        snapshot(quote(A, 15.0, today()));

        var rows = rows(controller.compare());

        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).containsEntry("total", 6300.0).containsEntry("live_total", 6600.0)
                .containsEntry("live_pnl_pct", 30.0).containsEntry("estimating", true);
        assertThat(rows.get(1)).containsEntry("total", 6300.0).containsEntry("live_total", null)
                .containsEntry("live_pnl_pct", null).containsEntry("estimating", false);
        verify(ledger).latestDisplayPrices(USER, List.of("active", "frozen"));
        verify(ledger, never()).latestDisplayPrices(eq(USER), anyString());
        verify(ledger).overview(USER, "active", RAW, false);
        verify(ledger).overview(USER, "frozen", RAW, false);
        verify(ledger).overview(USER, "active", Map.of(A, 15.0, B, 25.0), true);
        verify(ledger, never()).overview(eq(USER), eq("frozen"), anyMap(), eq(true));
        verifyNoInteractions(market);
    }

    static Stream<SnapshotQuote> invalidSnapshots() {
        return Stream.of(quote(A, null, today()), quote(A, 0.0, today()),
                quote(A, -1.0, today()), quote(A, Double.NaN, today()),
                quote(A, Double.POSITIVE_INFINITY, today()), quote(A, Double.NEGATIVE_INFINITY, today()),
                quote(A, 99.0, null), quote(A, 99.0, today() - 86_400_000L));
    }

    @ParameterizedTest
    @MethodSource("invalidSnapshots")
    void invalidSnapshotsDoNotOverrideOverviewOrCreateLiveCompare(SnapshotQuote invalid) {
        var account = account("default", "active");
        when(store.listAccounts(USER)).thenReturn(List.of(account));
        when(ledger.latestDisplayPrices(USER, "default")).thenReturn(RAW);
        when(ledger.latestDisplayPrices(USER, List.of("default"))).thenReturn(RAW);
        snapshot(invalid);

        var overview = controller.overview("default");
        var comparison = rows(controller.compare()).get(0);

        assertPrices(overview, 12.0, 25.0);
        assertThat(overview).containsEntry("estimating", false).containsEntry("total", 6300.0);
        assertThat(comparison).containsEntry("estimating", false).containsEntry("live_total", null)
                .containsEntry("total", 6300.0);
        verify(ledger, never()).overview(eq(USER), anyString(), anyMap(), eq(true));
    }

    @ParameterizedTest
    @MethodSource("invalidSnapshots")
    void badQuoteDoesNotDiscardAnotherValidLiveQuote(SnapshotQuote invalid) {
        account("default", "active");
        when(ledger.latestDisplayPrices(USER, "default")).thenReturn(RAW);
        snapshot(invalid, quote(B, 30.0, today()));

        var overview = controller.overview("default");

        assertPrices(overview, 12.0, 30.0);
        assertThat(overview).containsEntry("estimating", true).containsEntry("total", 7300.0);
    }

    @Test
    void snapshotFailureFallsBackToRawClose() {
        account("default", "active");
        when(ledger.latestDisplayPrices(USER, "default")).thenReturn(RAW);
        when(snapshots.size()).thenThrow(new IllegalStateException("cache unavailable"));

        assertThat(controller.overview("default")).containsEntry("total", 6300.0)
                .containsEntry("estimating", false);
    }

    @Test
    void overviewRecoversBeforeReadingAccountAndPrices() {
        account("default", "active");
        when(ledger.latestDisplayPrices(USER, "default")).thenReturn(RAW);

        controller.overview("default");

        var order = inOrder(ledger, store);
        order.verify(ledger).recover(USER, "default");
        order.verify(store).findAccount(USER, "default");
        order.verify(ledger).latestDisplayPrices(USER, "default");
    }

    @Test
    void compareRereadsRecoveredCashBeforeBatchValuation() {
        var recovered = account("default", "active");
        when(store.listAccounts(USER)).thenReturn(List.of(Map.of("id", "default", "cash", -1.0)));
        when(ledger.latestDisplayPrices(USER, List.of("default"))).thenReturn(RAW);

        controller.compare();

        var order = inOrder(ledger, store);
        order.verify(store).listAccounts(USER);
        order.verify(ledger).recover(USER, "default");
        order.verify(store).findAccount(USER, "default");
        order.verify(ledger).latestDisplayPrices(USER, List.of("default"));
        assertThat(recovered).containsEntry("cash", 100.0);
    }

    @Test
    void deleteRecoversBeforeCheckingHoldingsAndRefusesNonForcedDeletion() {
        account("default", "active");
        when(store.loadPositions(USER, "default")).thenReturn(Optional.of(
                Map.of("positions", Map.of(A, Map.of("qty", 100)))));

        assertThatThrownBy(() -> controller.deleteAccount(false, "default")).hasMessageContaining("force");

        var order = inOrder(ledger, store);
        order.verify(ledger).recover(USER, "default");
        order.verify(store).findAccount(USER, "default");
        order.verify(store).loadPositions(USER, "default");
        verify(store, never()).deleteAccount(USER, "default");
    }

    private Map<String, Object> account(String id, String status) {
        Map<String, Object> account = new LinkedHashMap<>(Map.of("id", id, "status", status,
                "cash", 100.0, "initial_cash", 5000.0));
        when(store.findAccount(USER, id)).thenReturn(Optional.of(account));
        when(ledger.stats(USER, id)).thenReturn(Map.of("rounds", 0, "win_rate", 0.0,
                "profit_loss_ratio", 0.0, "avg_holding_days", 0.0, "realized_pnl", 0.0,
                "max_drawdown", 0.0));
        when(store.loadNav(USER, id)).thenReturn(List.of());
        return account;
    }

    private void snapshot(SnapshotQuote... quotes) {
        when(snapshots.size()).thenReturn(quotes.length);
        when(snapshots.values()).thenReturn(List.of(quotes));
    }

    private static SnapshotQuote quote(String symbol, Double price, Long timestamp) {
        return new SnapshotQuote(symbol, null, price, null, null, null, null, null, null, null, timestamp);
    }

    private static long today() {
        return LocalDate.now(PaperRules.BEIJING).atTime(12, 0).atZone(PaperRules.BEIJING)
                .toInstant().toEpochMilli();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Map<String, Object> comparison) {
        return (List<Map<String, Object>>) comparison.get("accounts");
    }

    @SuppressWarnings("unchecked")
    private static void assertPrices(Map<String, Object> response, double a, double b) {
        var holdings = (List<Map<String, Object>>) response.get("holdings");
        assertThat(holdings).containsExactly(Map.of("symbol", A, "last_price", a),
                Map.of("symbol", B, "last_price", b));
    }
}
