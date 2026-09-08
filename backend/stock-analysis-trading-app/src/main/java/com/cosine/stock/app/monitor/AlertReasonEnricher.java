package com.cosine.stock.app.monitor;

import java.util.Map;

/**
 * 告警原因富化端口（票 M3-07）：发布前对命中事件就地注入异动解释——
 * message 附加「原因: {官方解读}」、事件携带标签/关键词 ext 键。
 *
 * <p>契约：实现必须<b>尽力而为</b>——拉取失败/超时/无数据一律静默降级为
 * 无原因（事件原样返回，不补造文案），绝不抛出、绝不阻塞告警主路径、
 * 不产生重试风暴（负缓存由实现内部承担）。
 */
public interface AlertReasonEnricher {

    /** 就地富化单个事件（canonical 化后的 Map；symbol 空白的事件不处理）。 */
    void enrich(Map<String, Object> event);
}
