package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.research.RetrospectExe;
import com.cosine.stock.client.exception.AgentErrors;
import com.cosine.stock.client.util.SafeEcho;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 判断对账端点（M13-P2 票，设计纪要 §二）：GET /api/retrospect——快照冻结
 * 时刻之后的价格事实 + 当时/当前环境两行（载荷语义见
 * {@link RetrospectExe}，只并置事实不评对错）。只读零写面；
 * {@code /api/research-artifacts} 同族（研究闭环时间最后一节）。
 */
@RestController
@RequestMapping("/api/retrospect")
public class RetrospectTspController {

    private final RetrospectExe retrospectExe;

    public RetrospectTspController(RetrospectExe retrospectExe) {
        this.retrospectExe = retrospectExe;
    }

    /**
     * @param symbol 标的（6 位数字自动补交易所后缀）
     * @param since  锚定日（快照 as_of_date，yyyy-MM-dd）
     * @param until  截止日，缺省最新 enriched 分区日
     */
    @GetMapping
    public Map<String, Object> retrospect(@RequestParam String symbol,
                                          @RequestParam String since,
                                          @RequestParam(required = false) String until) {
        LocalDate sinceDate = parseDate(since, "since");
        LocalDate untilDate = until == null || until.isBlank() ? null : parseDate(until, "until");
        return retrospectExe.retrospect(symbol, sinceDate, untilDate);
    }

    private static LocalDate parseDate(String text, String field) {
        try {
            return LocalDate.parse(text.trim());
        } catch (DateTimeParseException e) {
            throw new BizException(AgentErrors.PARAM_INVALID,
                    field + " 应为 yyyy-MM-dd: " + SafeEcho.sanitize(text));
        }
    }
}
