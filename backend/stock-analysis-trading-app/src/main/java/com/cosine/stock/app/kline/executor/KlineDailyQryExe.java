package com.cosine.stock.app.kline.executor;

import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.Thscode;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.List;

/**
 * 日K查询（票10）：按 thscode 读本地 Parquet，最近 N 交易日或日期区间。
 */
@Component
public class KlineDailyQryExe {

    private final ParquetKlineRepository repository;

    public KlineDailyQryExe(ParquetKlineRepository repository) {
        this.repository = repository;
    }

    public Result query(String symbol, int days) {
        String thscode = Thscode.normalize(symbol);
        return new Result(thscode, repository.readDaily(thscode, days));
    }

    public Result query(String symbol, LocalDate start, LocalDate end) {
        String thscode = Thscode.normalize(symbol);
        return new Result(thscode, repository.readDaily(thscode, start, end));
    }

    public record Result(String symbol, List<KlineRow> rows) {
    }
}
