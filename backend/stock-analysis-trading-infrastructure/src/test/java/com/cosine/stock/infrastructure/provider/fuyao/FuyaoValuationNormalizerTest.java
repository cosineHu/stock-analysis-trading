package com.cosine.stock.infrastructure.provider.fuyao;

import com.cosine.stock.domain.market.ValuationSnapshot;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M2-08：估值快照 normalizer——number/数值字符串两形态容错、null = 未披露
 * 原样保留（不补零不抛）、缺 thscode 行跳过、非对象 data 空 List。
 */
class FuyaoValuationNormalizerTest {

    private final FuyaoValuationNormalizer normalizer = new FuyaoValuationNormalizer();
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void parsesNumberStringAndNullForms() throws Exception {
        String wire = """
                {"item":[
                  {"thscode":"600001.SH","pe_ttm":15.5,"pe_mrq":"15.2","pb_mrq":2.5,
                   "ps_ttm":null,"pcf_ttm":9.9},
                  {"thscode":"000001.SZ","pe_ttm":null,"pe_mrq":null,"pb_mrq":null,
                   "ps_ttm":null,"pcf_ttm":null}
                ]}
                """;
        List<ValuationSnapshot> rows = normalizer.normalize(json.readTree(wire));

        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).symbol()).isEqualTo("600001.SH");
        assertThat(rows.get(0).peTtm()).isEqualTo(15.5);
        assertThat(rows.get(0).peMrq()).isEqualTo(15.2);   // 数值字符串形态
        assertThat(rows.get(0).psTtm()).isNull();          // 未披露 → null 原样
        assertThat(rows.get(1).symbol()).isEqualTo("000001.SZ");
        assertThat(rows.get(1).peTtm()).isNull();
    }

    @Test
    void skipsRowsWithoutThscodeAndToleratesNonNumericGarbage() throws Exception {
        String wire = """
                {"item":[
                  {"pe_ttm":15.5},
                  {"thscode":"600001.SH","pe_ttm":"not-a-number","pb_mrq":2.5}
                ]}
                """;
        List<ValuationSnapshot> rows = normalizer.normalize(json.readTree(wire));

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).peTtm()).isNull();   // 非数值 = 未披露语义
        assertThat(rows.get(0).pbMrq()).isEqualTo(2.5);
    }

    @Test
    void malformedThscodeRowSkippedInsteadOfAbortingBatch() throws Exception {
        String wire = """
                {"item":[
                  {"thscode":"BAD!!","pe_ttm":15.5},
                  {"thscode":"600001.SH","pe_ttm":16.0}
                ]}
                """;
        List<ValuationSnapshot> rows = normalizer.normalize(json.readTree(wire));

        // 畸形代码行跳过（与缺 thscode 同策略），坏行不丢整批
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).symbol()).isEqualTo("600001.SH");
        assertThat(rows.get(0).peTtm()).isEqualTo(16.0);
    }

    @Test
    void nonObjectDataYieldsEmptyList() throws Exception {
        assertThat(normalizer.normalize(json.readTree("null"))).isEmpty();
        assertThat(normalizer.normalize(json.readTree("[]"))).isEmpty();
        assertThat(normalizer.normalize(null)).isEmpty();
    }
}
