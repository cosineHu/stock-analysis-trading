/**
 * 对外契约层（client）：{@code com.cosine.stock.api} 放 ServiceI 服务接口，
 * {@code com.cosine.stock.dto} 放 Cmd/Qry/DTO/Event 与 ErrorCode。
 * 本模块不依赖任何内部模块，是被依赖的最底层（domain → client）。
 */
package com.cosine.stock.api;
