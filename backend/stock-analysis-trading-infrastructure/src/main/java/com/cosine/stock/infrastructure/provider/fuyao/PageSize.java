package com.cosine.stock.infrastructure.provider.fuyao;

/**
 * page/size 分页模型（fuyao 部分端点使用，如财务/元信息分页）。
 * 与 limit/offset 模型（{@link LimitOffset}）在类型层互斥。
 */
public record PageSize(int page, int size) {

    public PageSize {
        if (page < 1 || size <= 0) {
            throw new IllegalArgumentException("illegal page/size: " + page + "/" + size);
        }
    }
}
