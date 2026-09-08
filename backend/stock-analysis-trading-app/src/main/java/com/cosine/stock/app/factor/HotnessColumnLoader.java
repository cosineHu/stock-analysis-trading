package com.cosine.stock.app.factor;

import com.cosine.stock.domain.factor.FactorMatrix;
import com.cosine.stock.domain.factor.HeatColumns;
import com.cosine.stock.infrastructure.storage.hotness.FuyaoHotSnapshotRepository;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 热度列装载器（票 M4-08）：把快照累积时序（V19 fuyao_hot_snapshots，hot 榜）
 * 物化为面板 {@link HeatColumns#RANK} 列——「求值时经专用列注入」最小实现
 * （FactorPanelBuilder 归并行票独占不可改，本类为其独立旁路；已声明裁量）。
 *
 * <p><b>接线缝（声明）</b>：面板装配方在求值前调用
 * {@link #inject(FactorMatrix, long)}——先经 {@link HotnessDataExe#refresh}
 * 按需拉取（TTL/单飞/负缓存收口，无 key 零网络零报错），再从累积表读列。
 * {@link #inject(FactorMatrix)} 为纯读重载（不触发拉取，评估路径零网络）。
 *
 * <p><b>对齐口径（声明）</b>：列值按面板行 (symbol, date) 精确匹配累积快照
 * ——无快照日 → NaN（null 不补零、不前向填充冒充）；快照仅拉取日存在，
 * 因子冷启动窗口内值 null 是「降级点亮」的如实形态而非缺陷。列不入面板时
 * 引用面走既有 E013 fail-closed（票05 降级路径）。
 */
@Component
public class HotnessColumnLoader {

    private final HotnessDataExe hotnessData;
    private final FuyaoHotSnapshotRepository repository;

    public HotnessColumnLoader(HotnessDataExe hotnessData,
                               FuyaoHotSnapshotRepository repository) {
        this.hotnessData = hotnessData;
        this.repository = repository;
    }

    /** 面板注入（按需拉取 + 读累积；用户维度仅为拉取触发，列值全局共享）。 */
    public FactorMatrix inject(FactorMatrix panel, long userId) {
        hotnessData.refresh(userId);   // 尽力而为：无 key/失败负缓存，不抛出
        return inject(panel);
    }

    /** 纯读注入（零网络）：累积历史为空 → 面板原样返回（列缺席 = 因子降级）。 */
    public FactorMatrix inject(FactorMatrix panel) {
        if (panel.rowCount() == 0 || panel.hasColumn(HeatColumns.RANK)) {
            return panel;
        }
        List<FuyaoHotSnapshotRepository.RankPoint> points =
                repository.rankPoints(HotnessDataExe.Board.HOT.wire(), null, null);
        if (points.isEmpty()) {
            return panel;
        }
        Map<String, Integer> bySymbolDate = new HashMap<>(points.size() * 2);
        for (FuyaoHotSnapshotRepository.RankPoint point : points) {
            bySymbolDate.put(point.symbol() + "@" + point.date(), point.rank());
        }
        double[] column = new double[panel.rowCount()];
        for (int i = 0; i < panel.rowCount(); i++) {
            Integer rank = bySymbolDate.get(panel.symbol(i) + "@" + panel.date(i));
            column[i] = rank == null ? Double.NaN : rank;
        }
        return panel.withColumns(Map.of(HeatColumns.RANK, column));
    }
}
