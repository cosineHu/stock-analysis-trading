package com.cosine.stock.infrastructure.provider.fuyao;

/**
 * limit/offset 分页模型（如快照全市场分页：limit=100&offset=0）。
 * 与 page/size 模型（{@link PageSize}）在类型层互斥，拼错无法编译
 * （ADR-0003 契约陷阱：两种分页模型不混用）。
 */
public record LimitOffset(int limit, int offset) {

    public LimitOffset {
        if (limit <= 0 || offset < 0) {
            throw new IllegalArgumentException("illegal limit/offset: " + limit + "/" + offset);
        }
    }
}
