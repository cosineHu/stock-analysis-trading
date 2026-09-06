package com.cosine.stock.app.realtime.executor;

import com.cosine.stock.domain.market.SnapshotQuote;

import java.util.List;

/**
 * 快照取数端口（票12）：轮询器只依赖本端口（{@link SnapshotFetchExe} 为生产实现），
 * 单例/门控单测可用函数式替身。
 */
@FunctionalInterface
public interface SnapshotFetcher {

    List<SnapshotQuote> fetch(List<String> symbols);
}
