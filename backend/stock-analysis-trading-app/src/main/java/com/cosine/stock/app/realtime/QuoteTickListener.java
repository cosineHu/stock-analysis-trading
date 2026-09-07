package com.cosine.stock.app.realtime;

/**
 * 行情轮询节拍回调（票 M3-05，方向 app→app）：轮询器每轮<b>快照成功落缓存</b>后
 * 逐个通知监听者（监控评估引擎挂此钩子实现「快照更新后一轮评估」）。
 *
 * <p>约定：空快照轮（上游失败/门控关闭）不回调——没有新数据就没有新判定；
 * 监听者须自行容错（轮询器吞异常保调度，但监听内异常同样被隔离）；
 * 回调在轮询单线程上同步执行，监听者不应长时间阻塞。
 */
@FunctionalInterface
public interface QuoteTickListener {

    /** 一轮快照刷新（cache.replaceAll + SSE 广播）完成后回调。 */
    void onQuoteTick();
}
