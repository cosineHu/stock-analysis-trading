package com.cosine.stock.domain.market;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * instruments 维表（票10）：TSP symbol ↔ thscode 双向解析。
 * 注册时自动把裸代码（600519）与规范形（600519.SH）都登记为别名，
 * resolveToThscode 可从任意别名拿规范标识，thscodeToSymbol 反查。
 */
public final class InstrumentTable {

    /** alias（小写）→ thscode 规范形；thscode 自身也入表。 */
    private final Map<String, String> aliasToThscode = new HashMap<>();

    public static InstrumentTable of(Iterable<String> thscodes) {
        InstrumentTable table = new InstrumentTable();
        for (String code : thscodes) {
            table.register(code);
        }
        return table;
    }

    /** 注册一个 thscode（裸 6 位或带后缀均可）。 */
    public void register(String codeOrThscode) {
        String thscode = Thscode.normalize(codeOrThscode);
        aliasToThscode.put(thscode.toLowerCase(), thscode);
        aliasToThscode.put(thscode.substring(0, 6), thscode);
    }

    /** 任意已知别名 → thscode；未知别名按规则推断（推断得出即接受）。 */
    public Optional<String> resolveToThscode(String symbol) {
        if (symbol == null) {
            return Optional.empty();
        }
        String hit = aliasToThscode.get(symbol.toLowerCase());
        if (hit != null) {
            return Optional.of(hit);
        }
        return Thscode.isValid(symbol) ? Optional.of(Thscode.normalize(symbol)) : Optional.empty();
    }

    /** thscode → 注册时的显示 symbol（当前与 thscode 同形，保留缝以接 TSP 命名差异）。 */
    public Optional<String> thscodeToSymbol(String thscode) {
        return Optional.ofNullable(aliasToThscode.get(Thscode.normalize(thscode).toLowerCase()));
    }

    public Set<String> thscodes() {
        return new LinkedHashSet<>(aliasToThscode.values());
    }
}
